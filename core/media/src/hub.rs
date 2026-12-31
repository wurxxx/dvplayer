//! 聚合层：把多个媒体源合并成「一个界面」。
//!
//! 为什么要放在核心里：Android / TV / macOS 也要同样的合并规则，写在 UI 里等于
//! 每个端抄一遍（ARCHITECTURE §1.2）。
//!
//! 身份规则：对外所有 id 都是 `<sourceId>:<rawId>`，图片路径同理
//! （`<sourceId>:/4e/05/poster.webp`）。适配器内部只认自己的裸 id，
//! 进出聚合层时统一加/去前缀，界面拿到的 id 始终可以跨源唯一定位。

use std::collections::HashMap;
use std::sync::atomic::AtomicU64;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;

use crate::error::{MediaError, Result};
use crate::models::{
    Person,
    MediaInfo,
    Genre, ImageSource, ItemSource, ListQuery, LiveProgramme, MediaDetail, MediaItem, MediaKind,
    MediaLibrary, Paged, PlayRecord, PlaySource, SearchResult, SourceFailure,
};
use crate::sources::{create, MediaSource, SourceConfig};

mod discovery;

/// 分隔符：源的 id 来自配置（guid / uuid），不会含冒号。
const SEP: char = ':';

pub struct MediaHub {
    entries: Vec<Entry>,
    /// 详情短缓存：详情页的「资源」区会再要一次 detail，直接复用。
    /// 收藏 / 标记看完时清掉，其余字段（简介、季集数）基本不变。
    /// 共享自 `Arc`：FFI 读锁内只复制一份浅快照（entries + 这些 Arc），
    /// 放锁后再联网 / 读写缓存，避免读锁覆盖网络把建连写锁 convoy 卡住。
    details: Arc<Mutex<HashMap<String, (Instant, MediaDetail)>>>,
    /// 媒体信息长缓存：轨道清单不会变，重进同一部片不用再问服务器。
    infos: Arc<Mutex<HashMap<String, (Instant, MediaInfo)>>>,
    /// 搜索结果短缓存：详情页「资源」每次都要按标题搜一遍（飞牛约 1 秒）。
    searches: Arc<Mutex<HashMap<(String, String), (Instant, Vec<MediaItem>)>>>,
    /// 内容身份缓存：播放进度上报很频繁，不能每次都查详情/刮削。
    identities: Arc<Mutex<HashMap<String, (Instant, ContentIdentity)>>>,
    /// 缓存失效代次：源替换 / 写入失效时递增。快照在创建时记下代次，
    /// 放锁后的旧快照查询回来发现代次变了就不再回填共享缓存，避免把旧源数据
    /// 写回刚清空的缓存。
    cache_epoch: Arc<AtomicU64>,
    /// 本实例创建时的代次；`None` 表示主 hub（直接调用不走快照）。
    snapshot_epoch: Option<u64>,
}

/// 用于跨源继续观看的可靠内容身份（电影 TMDB / 剧集 TMDB + 季集）。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ContentIdentity {
    pub content_key: String,
    pub title: String,
    pub series_title: String,
    pub season: u32,
    pub episode: u32,
}

/// 只有本地/STRM/网盘这类「本机文件」的进度由客户端负责；
/// Emby/Jellyfin/Plex/飞牛的服务端进度始终以服务器为准，不用统一记录覆盖起点。
pub fn local_progress_kind(kind: &str) -> bool {
    matches!(kind, "local" | "strm" | "p115" | "quark" | "custom")
}

const IDENTITY_TTL: Duration = Duration::from_secs(10 * 60);

/// 同步对象海报不依赖源路由：`syncobj:<id>` 由客户端按需走 v2.object.cache
/// 解密到本机缓存再读出；核心只需把对象 ID 交还，不冒充本地文件/HTTP。
fn sync_object_image(object_id: &str) -> Result<ImageSource> {
    if !crate::sync::object_store::is_valid_object_id(object_id) {
        return Err(MediaError::Other("同步图片对象 ID 无效".into()));
    }
    Ok(ImageSource {
        url: String::new(),
        headers: Vec::new(),
        proxy: String::new(),
        object_id: Some(object_id.to_owned()),
    })
}

/// 同步图片路径有两形：裸 `syncobj:<id>`（目录管理与刮削管理直接返回）
/// 和带源前缀 `<source>:syncobj:<id>`（媒体条目经 qualify 后的形态）。
/// 对象不依赖源路由，二者都直接交给对象缓存。
fn sync_object_id(path: &str) -> Option<&str> {
    if let Some(id) = path.strip_prefix("syncobj:") {
        return (!id.is_empty()).then_some(id);
    }
    path.find(":syncobj:")
        .map(|index| &path[index + ":syncobj:".len()..])
        .filter(|id| !id.is_empty())
}

const DETAIL_TTL: Duration = Duration::from_secs(60);
const INFO_TTL: Duration = Duration::from_secs(30 * 60);
const SEARCH_TTL: Duration = Duration::from_secs(2 * 60);
/// 缓存条目上限：逛一晚上也不该一直涨。
const CACHE_LIMIT: usize = 64;

/// `libraries()` / `records()` 逐源收集的并发上限。
///
/// 取值理由：
/// - 真实部署一般 1–4 个源，取 4 让常见配置下所有源同时开问，墙钟时间从
///   「各源耗时之和」变成「最慢一个源」；
/// - 源更多时分批问，避免一窝蜂打服务器：飞牛 `/item/list` 实测 4 路并发
///   就会互相拖慢（见 ffi.rs 的 Gate 注释），库列表 / 播放记录虽然请求更轻，
///   同样压到 4 是稳妥口径；
/// - 每个 worker 是阻塞 I/O 线程，4 个线程的开销可忽略。
const COLLECT_CONCURRENCY: usize = 4;

/// 瞬时错误的自动重试次数：只重试一次。
///
/// 取值理由：真服务器实测的瞬时错误（并发登录限流、设备上限、连接抖动）
/// 多为服务端短暂状态，一次重试就能等到窗口滑过；而源真的挂了 / 配置错了
/// 是永久错误（见 [`is_transient`]），不在此列。只试一次也保证「坏源」
/// 的报错延迟有上界，不会变成长时间挂起。
const RETRY_LIMIT: usize = 1;

/// 重试前的退避等待：500ms（任务给的区间 300–800ms 取中）。
///
/// 取值理由：实测的限流窗口（fnos 并发登录 `-8`、emby 设备上限 403）都是
/// 秒级以内，500ms 足够等窗口滑过再试；而 collect 本身是并行的，最慢一源
/// 多付「退避 + 一次重问」，500ms 是用户可感知的延迟下限。
/// 退避发生在闸门槽位释放之后（见 [`MediaHub::collect_with`]），不占着
/// 槽位干等，不挤占其它源。
const RETRY_BACKOFF: Duration = Duration::from_millis(500);

#[derive(Clone)]
pub(crate) struct Entry {
    id: String,
    /// 适配器用 `Arc` 持有：FFI 里有「读锁内只查实例、放锁再联网」的路径
    /// （统计刷新复用实例），需要把实例所有权带出读锁，见
    /// [`MediaHub::source_instance_owned`]。
    source: Arc<dyn MediaSource>,
    offline: bool,
}

/// 并行建连的一个结果。界面用它显示每个源连没连上、花了多久。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceConnect {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub ok: bool,
    pub offline_index: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 建连（含登录）耗时，毫秒。
    pub ms: u64,
    /// 网络往返延迟（毫秒）。本地目录没有，探测失败也没有。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    /// 这次真正连上的线路（多线路源自动换过之后就是新线路）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base: Option<String>,
}

/// 跨源收集里单个源的失败原因直接复用 [crate::models::SourceFailure]
/// （`source_id` / `source_name` / `error`，与聚合搜索的失败清单同口径）。
///
/// [`MediaHub::collect_with_failures`] 的结果：成功项 + 各源失败清单 +
/// 最后一个失败源的原始错误（全失败时给 [`MediaHub::collect_with`] 上抛）。
struct Collected<U> {
    items: Vec<U>,
    failures: Vec<SourceFailure>,
    last_error: Option<MediaError>,
}

/// 一个源建连的结果：适配器（成功时）+ 给界面的状态。失败时带错误文本。
type LoginOutcome = (
    SourceConfig,
    std::result::Result<Box<dyn MediaSource>, String>,
    SourceConnect,
);

/// 创建 + 登录一个源，顺带测一次延迟。跑在建连线程里，不碰任何共享结构。
///
/// 多线路的 HTTP 源按 `base` → `lines` 的顺序逐条试，第一条登录成功的就是
/// 本次使用的线路；全部失败时把最后一条的错误带回去（提示里带上线路数）。
fn login_one(config: SourceConfig) -> LoginOutcome {
    let started = Instant::now();
    let bases = config.line_candidates();
    let mut last_error: Option<String> = None;
    let mut auth_count = 0usize;
    let mut first_auth: Option<String> = None;
    let mut success: Option<(SourceConfig, Box<dyn MediaSource>)> = None;
    let mut offline_index = false;

    for base in &bases {
        let mut attempt = config.clone();
        attempt.base = base.clone();
        match create(&attempt) {
            Some(mut source) => match source.login() {
                Ok(()) => {
                    success = Some((attempt, source));
                    break;
                }
                Err(err) => {
                    offline_index = matches!(config.kind.as_str(), "p115" | "quark")
                        && matches!(&err, MediaError::Other(s) if s.starts_with("NETWORK_UNAVAILABLE:") || s.starts_with("TIMEOUT:"))
                        && crate::catalog::offline_index(&config);
                    let text = err.to_string();
                    if login_error_is_auth(&err) {
                        auth_count += 1;
                        first_auth.get_or_insert_with(|| text.clone());
                    }
                    last_error = Some(text);
                    if offline_index { break; }
                }
            },
            None => {
                last_error = Some(format!("不支持的源类型：{}", config.kind));
                break;
            }
        }
    }

    let (effective, result) = match success {
        Some((effective, source)) => (effective, Ok(source)),
        None => {
            let error = if bases.len() > 1 {
                let total = bases.len();
                match (first_auth, last_error) {
                    // 全是认证失败：说「登录失败」，不要说「连不上」。
                    (Some(auth), Some(_)) if auth_count == total => {
                        format!("{total} 条线路都登录失败：{auth}")
                    }
                    // 混合：两类都报，认证文案排在前面——密码错不被连接失败吞掉。
                    (Some(auth), Some(_)) => format!(
                        "{total} 条线路都没连上（{auth_count} 条认证失败、{} 条连接失败）：{auth}",
                        total - auth_count
                    ),
                    (None, Some(other)) => format!("{total} 条线路都连不上：{other}"),
                    // 有认证失败必有 last_error，逻辑上到不了；防御性兜底。
                    (Some(auth), None) => format!("{auth_count} 条线路登录失败：{auth}"),
                    (None, None) => "没有可用的线路地址".to_string(),
                }
            } else {
                last_error.unwrap_or_else(|| "没有可用的线路地址".to_string())
            };
            (config.clone(), Err(error))
        }
    };

    // 登录成功后再测一次往返：连接池已热，量到的是真正的延迟，
    // 而不是 DNS / TLS 握手的开销。
    let latency = if result.is_ok() {
        probe_latency(&effective)
    } else {
        None
    };

    let base = result.is_ok().then(|| effective.base.clone());
    // 登录后适配器可能把占位名换成服务器自己的名字（Emby/Jellyfin 从
    // `/System/Info/Public` 读），界面要拿到这个最终名字，而不是配置里的「Emby」。
    let name = match &result {
        Ok(source) => source.name().to_string(),
        Err(_) => config.name.clone(),
    };
    let info = match &result {
        Ok(_) => SourceConnect {
            offline_index: false,
            id: config.id.clone(),
            name,
            kind: config.kind.clone(),
            ok: true,
            error: None,
            ms: started.elapsed().as_millis() as u64,
            latency_ms: latency,
            base,
        },
        Err(error) => SourceConnect {
            offline_index,
            id: config.id.clone(),
            name: config.name.clone(),
            kind: config.kind.clone(),
            ok: false,
            error: Some(error.clone()),
            ms: started.elapsed().as_millis() as u64,
            latency_ms: None,
            base: None,
        },
    };

    (effective, result, info)
}

/// 并行建连多个源，**不碰聚合层**：每连好一个就把适配器交给 `on_result`。
///
/// FFI 用它来实现「谁连完谁先挂」：回调里短暂持有 `Mutex<MediaHub>` 推一条，
/// 慢源不会挡住其它源的查询——以前整个 `dv_hub_add_many_stream` 期间都持有
/// 那把锁，首页明明有一个源已经连上，也要等最慢的那个超时才出内容。
///
/// `on_result` 从多个建连线程同时进来，实现方自己保证线程安全。
/// 返回结果保持 `configs` 的顺序。
pub fn connect_many<F>(configs: &[SourceConfig], on_result: F) -> Vec<SourceConnect>
where
    F: Fn(SourceConfig, std::result::Result<Box<dyn MediaSource>, String>, SourceConnect) + Sync,
{
    let on_result = &on_result;
    let (tx, rx) = std::sync::mpsc::channel::<(usize, SourceConnect)>();
    let mut slots: Vec<Option<SourceConnect>> = (0..configs.len()).map(|_| None).collect();

    std::thread::scope(|scope| {
        let mut handles = Vec::with_capacity(configs.len());
        for (index, config) in configs.iter().cloned().enumerate() {
            let tx = tx.clone();
            let worker = config.clone();
            handles.push((index, config, scope.spawn(move || {
                let (config, result, info) = login_one(worker);
                on_result(config, result, info.clone());
                let _ = tx.send((index, info));
            })));
        }
        drop(tx);

        for (index, info) in rx {
            slots[index] = Some(info);
        }

        for (index, config, handle) in handles {
            if handle.join().is_err() && slots[index].is_none() {
                let info = SourceConnect {
                    offline_index: false,
                    id: config.id.clone(),
                    name: config.name.clone(),
                    kind: config.kind.clone(),
                    ok: false,
                    error: Some("建连线程异常退出".to_string()),
                    ms: 0,
                    latency_ms: None,
                    base: None,
                };
                on_result(config, Err("建连线程异常退出".to_string()), info.clone());
                slots[index] = Some(info);
            }
        }
    });

    slots.into_iter().flatten().collect()
}

/// 合并前先记下是哪个入口给的库，用来给库 id 和海报路径加入口前缀。
struct QualifiedLibrary {
    entry_id: String,
    library: MediaLibrary,
}

impl QualifiedLibrary {
    fn into_library(self) -> MediaLibrary {
        let Self { entry_id, mut library } = self;
        library.id = qualify(&entry_id, &library.id);
        library.poster_path = qualify_opt(&entry_id, library.poster_path.take());
        library.source_id = entry_id;
        library
    }
}

/// 测一次已登录源的网络延迟：先预热建立连接，再计时一次请求。
///
/// 只测走 HTTP 的源（本地目录没有「延迟」）；3 秒超时、拿不到响应就返回 None。
/// 用与适配器相同的客户端构造，所以源的代理设置同样生效。
/// Plex 源卡同样显示延迟：探针只是对 base 发一次 GET，有没有 401 都算有响应。
fn probe_latency(config: &SourceConfig) -> Option<u64> {
    if !matches!(
        config.kind.as_str(),
        "fnos" | "feiniu" | "emby" | "jellyfin" | "webdav" | "plex"
    ) {
        return None;
    }

    let url = config.base.trim().trim_end_matches('/');
    if url.is_empty() {
        return None;
    }

    let client = crate::sources::http_client(&config.proxy);
    let timeout = Duration::from_secs(3);

    // 第一次可能要走 DNS + TCP + TLS，结果不计时。
    let _ = client.get(url).timeout(timeout).send();

    let started = Instant::now();
    match client.get(url).timeout(timeout).send() {
        Ok(_) => Some(started.elapsed().as_millis() as u64),
        Err(_) => None,
    }
}

impl Default for MediaHub {
    fn default() -> Self {
        Self::new()
    }
}

impl MediaHub {
    pub fn new() -> Self {
        Self {
            entries: Vec::new(),
            details: Arc::new(Mutex::new(HashMap::new())),
            infos: Arc::new(Mutex::new(HashMap::new())),
            searches: Arc::new(Mutex::new(HashMap::new())),
            identities: Arc::new(Mutex::new(HashMap::new())),
            cache_epoch: Arc::new(AtomicU64::new(0)),
            snapshot_epoch: None,
        }
    }

    // —— 缓存 ——

    fn cached_detail(&self, id: &str) -> Option<MediaDetail> {
        let mut map = self.details.lock().ok()?;
        match map.get(id) {
            Some((at, value)) if at.elapsed() < DETAIL_TTL => Some(value.clone()),
            Some(_) => {
                map.remove(id);
                None
            }
            None => None,
        }
    }

    fn store_detail(&self, id: &str, detail: &MediaDetail) {
        let Ok(mut map) = self.details.lock() else { return };
        if !self.cache_writable() {
            return;
        }
        if map.len() >= CACHE_LIMIT {
            map.clear();
        }
        map.insert(id.to_string(), (Instant::now(), detail.clone()));
    }

    /// 快照写缓存前校验代次：旧快照不能把替换前 / 失效前的数据写回共享缓存。
    /// 必须在持有对应缓存锁时调用，保证与失效清理串行。
    fn cache_writable(&self) -> bool {
        self.snapshot_epoch.map_or(true, |epoch| {
            epoch == self.cache_epoch.load(std::sync::atomic::Ordering::SeqCst)
        })
    }

    fn bump_cache_epoch(&self) {
        self.cache_epoch
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    }

    /// 收藏 / 标记看完之后详情会变：只清这一条。
    fn invalidate_detail(&self, id: &str) {
        self.bump_cache_epoch();
        if let Ok(mut map) = self.details.lock() {
            map.remove(id);
        }
    }

    /// 播放回写（进度 / 播完）之后详情会变：续播点、已观看、下一集都可能改。
    /// 回写的是**集**的 id、详情缓存的是**剧**的 id，对不上，所以按源整批清掉；
    /// 只清这个源自己的详情与搜索，保留 `infos`（轨道不变）和 `identities`
    /// （进度上报每 10 秒一次，不能每次都重新查详情 / 刮削）。
    fn invalidate_progress_source(&self, source_id: &str) {
        self.bump_cache_epoch();
        let prefix = format!("{source_id}:");
        if let Ok(mut map) = self.details.lock() {
            map.retain(|key, _| !key.starts_with(&prefix));
        }
        if let Ok(mut map) = self.searches.lock() {
            map.retain(|(id, _), _| id != source_id);
        }
    }

    /// 进度 / 已观看变了，搜索结果里的 `progress` / `watched` 也一起过期；
    /// 只清这个源的搜索，其它源不受影响。
    fn invalidate_source_searches(&self, source_id: &str) {
        self.bump_cache_epoch();
        if let Ok(mut map) = self.searches.lock() {
            map.retain(|(id, _), _| id != source_id);
        }
    }

    /// 源替换（重连 / 改配置）才清这个源全部四类缓存。
    fn invalidate_source(&self, source_id: &str) {
        self.bump_cache_epoch();
        let prefix = format!("{source_id}:");
        if let Ok(mut map) = self.details.lock() {
            map.retain(|key, _| !key.starts_with(&prefix));
        }
        if let Ok(mut map) = self.infos.lock() {
            map.retain(|key, _| !key.starts_with(&prefix));
        }
        if let Ok(mut map) = self.identities.lock() {
            map.retain(|key, _| !key.starts_with(&prefix));
        }
        if let Ok(mut map) = self.searches.lock() {
            map.retain(|(id, _), _| id != source_id);
        }
    }

    fn source_of(item_id: &str) -> &str {
        item_id
            .split_once(':')
            .map(|(source_id, _)| source_id)
            .unwrap_or(item_id)
    }

    fn cached_info(&self, id: &str) -> Option<MediaInfo> {
        let mut map = self.infos.lock().ok()?;
        match map.get(id) {
            Some((at, value)) if at.elapsed() < INFO_TTL => Some(value.clone()),
            Some(_) => {
                map.remove(id);
                None
            }
            None => None,
        }
    }

    fn store_info(&self, id: &str, info: &MediaInfo) {
        let Ok(mut map) = self.infos.lock() else { return };
        if !self.cache_writable() {
            return;
        }
        if map.len() >= CACHE_LIMIT {
            map.clear();
        }
        map.insert(id.to_string(), (Instant::now(), info.clone()));
    }

    /// 直接挂一个适配器（测试与将来的「本地目录源」用）。
    pub fn add_source(&mut self, id: &str, mut source: Box<dyn MediaSource>) -> Result<()> {
        source.login()?;
        self.replace_entry(id, source);
        Ok(())
    }

    /// 添加并登录一个源。单个源失败不影响其它源，由调用方决定怎么提示。
    pub fn add(&mut self, config: &SourceConfig) -> Result<()> {
        let source = create(config).ok_or_else(|| MediaError::Other(format!(
            "不支持的源类型：{}",
            config.kind
        )))?;

        self.add_source(&config.id, source)
    }

    /// 把已经登录好的适配器挂进来。
    ///
    /// FFI 走的是「谁连完谁先挂」：`connect_many` 每交出一个源就短暂加锁调它一次，
    /// 慢源不会再挡住其它源的 `libraries()` / `items()`。
    pub fn push_source(&mut self, id: &str, source: Box<dyn MediaSource>) {
        self.replace_entry(id, source);
    }

    pub(crate) fn push_offline_index(&mut self, id: &str, source: Box<dyn MediaSource>) {
        self.replace_entry(id, source);
        if let Some(entry) = self.entries.iter_mut().find(|entry| entry.id == id) {
            entry.offline = true;
        }
    }

    /// 同 id 的源替换旧的，而不是再挂一份。
    ///
    /// 改配置、重连、加第二个源之后重新 `addMany`，同一个源都会被再交一次；
    /// 如果直接 push，`libraries()` 就会返回重复的库 id，界面列表的 key 直接撞车。
    fn replace_entry(&mut self, id: &str, source: Box<dyn MediaSource>) {
        // 只清这个源的缓存（键都带源前缀）；换/重连一个源不该把其它源
        // 已经加载好的详情、搜索缓存一起打掉。
        self.invalidate_source(id);
        if let Some(slot) = self.entries.iter_mut().find(|e| e.id == id) {
            slot.source = Arc::from(source);
            slot.offline = false;
        } else {
            self.entries.push(Entry {
                id: id.to_string(),
                offline: false,
                source: Arc::from(source),
            });
        }
    }

    /// 并行建连多个源，不回报中间状态（一次性拿全部结果）。
    pub fn add_many(&mut self, configs: &[SourceConfig]) -> Vec<SourceConnect> {
        self.add_many_stream(configs, |_| {})
    }

    /// 并行建连多个源：每个源一个线程去创建 + 登录，**谁先连完谁先挂进聚合层**。
    /// 登录是网络等待，串行时 3 个服务器就要等 3 份时间。
    ///
    /// `on_done` 在**每个源刚连完时**立即调用（哪个快哪个先到），界面不用等
    /// 最慢的那个才更新状态。线程里只碰自己的适配器，`entries` 只由本线程写，
    /// 所以不用加锁；慢源还没连完，先连上的源已经可以查了。
    ///
    /// 失败的源带 `error` 返回，不影响其它源；`ms` 是建连（含登录）耗时。
    /// 返回结果保持 `configs` 的顺序。
    pub fn add_many_stream<F>(&mut self, configs: &[SourceConfig], on_done: F) -> Vec<SourceConnect>
    where
        F: Fn(SourceConnect) + Sync,
    {
        let on_done = &on_done;
        let (tx, rx) = std::sync::mpsc::channel::<(usize, LoginOutcome)>();
        let mut slots: Vec<Option<SourceConnect>> = (0..configs.len()).map(|_| None).collect();

        std::thread::scope(|scope| {
            let mut handles = Vec::with_capacity(configs.len());
            for (index, config) in configs.iter().cloned().enumerate() {
                let tx = tx.clone();
                let worker = config.clone();
                handles.push((index, config, scope.spawn(move || {
                    let done = login_one(worker);
                    on_done(done.2.clone());
                    let _ = tx.send((index, done));
                })));
            }
            drop(tx);

            // 谁先连完谁先到：先到的源立刻挂进来，后面的查询不用等慢源。
            for (index, (config, result, info)) in rx {
                if let Ok(source) = result {
                    self.push_source(&config.id, source);
                }
                slots[index] = Some(info);
            }

            // 建连线程 panic 的源补一条失败结果（以前靠 join 的 Err 分支）。
            for (index, config, handle) in handles {
                if handle.join().is_err() && slots[index].is_none() {
                    let info = SourceConnect {
                        offline_index: false,
                        id: config.id,
                        name: config.name,
                        kind: config.kind,
                        ok: false,
                        error: Some("建连线程异常退出".to_string()),
                        ms: 0,
                        latency_ms: None,
                        base: None,
                    };
                    on_done(info.clone());
                    slots[index] = Some(info);
                }
            }
        });

        slots.into_iter().flatten().collect()
    }

    /// 已连接的源（id, 名称, 类型），设置页用它显示健康状态。
    pub fn sources(&self) -> Vec<SourceInfo> {
        self.entries
            .iter()
            .map(|e| SourceInfo {
                id: e.id.clone(),
                name: e.source.name().to_string(),
                kind: e.source.kind().to_string(),
            })
            .collect()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// 所有源的媒体库；某个源失败就跳过它，全失败才报错。
    /// 逐源收集是并发的（带 [`COLLECT_CONCURRENCY`] 闸门），输出顺序与串行版一致；
    /// 瞬时错误（限流 / 设备上限类）退避后自动重试一次（见 [`is_transient`]）。
    ///
    /// 标题保持服务器原名。两个源都叫「影视」时也不再拼「· 源名」：
    /// 名字来自核心、三端同时消费，拼进去会污染搜索与库内页标题，还会被
    /// 烙进生成的海报墙封面。是否标来源由 UI 按当前可见范围决定（重名时
    /// 卡片下方另起一行显示服务器名）。
    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        Self::libraries_on(&self.entries)
    }

    /// [`MediaHub::libraries`] 的本体：作用在 entries 快照上，供 FFI 在**读锁外**
    /// 调用（先 [`MediaHub::entries_snapshot`] 抄快照、放锁、再进来联网）。
    pub(crate) fn libraries_on(entries: &[Entry]) -> Result<Vec<MediaLibrary>> {
        let list = Self::collect_on(
            entries,
            |entry| entry.source.libraries(),
            |entry, library| QualifiedLibrary {
                entry_id: entry.id.clone(),
                library,
            },
        )?;

        Ok(list.into_iter().map(QualifiedLibrary::into_library).collect())
    }

    /// 媒体库列表 + 各源读取失败原因：与 [libraries] 同一轮并发取数，但不吞掉
    /// 失败源的错误——登录成功（源显示已连接）而库列表请求被服务端拒绝的源
    /// （如 403 TELEGRAM_NOT_BOUND）在这里留下原因，界面据此解释「已连接却
    /// 没内容」，不再静默落成空态。成功项口径与 [libraries] 一致（含源前缀）。
    pub fn libraries_with_errors(&self) -> Result<(Vec<MediaLibrary>, Vec<SourceFailure>)> {
        Self::libraries_with_errors_on(&self.entries)
    }

    /// [`MediaHub::libraries_with_errors`] 的本体：作用在 entries 快照上，
    /// 供 FFI 在读锁外调用。
    pub(crate) fn libraries_with_errors_on(
        entries: &[Entry],
    ) -> Result<(Vec<MediaLibrary>, Vec<SourceFailure>)> {
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        let collected = Self::collect_with_failures_on(
            entries,
            &gate,
            |entry| entry.source.libraries(),
            |entry, library| QualifiedLibrary {
                entry_id: entry.id.clone(),
                library,
            },
        );
        Ok((
            collected
                .items
                .into_iter()
                .map(QualifiedLibrary::into_library)
                .collect(),
            collected.failures,
        ))
    }

    /// 切换单个源时不等待其他媒体库，也不吞掉目标源的错误。
    pub fn source_libraries(&self, source_id: &str) -> Result<Vec<MediaLibrary>> {
        let entry = self.source_entry(source_id)?;
        Ok(entry.source.libraries()?.into_iter()
            .map(|library| QualifiedLibrary { entry_id: entry.id.clone(), library }.into_library())
            .collect())
    }

    /// 单个已连接源的 v2 首页；栏目与条目 ID 与目录接口同样加上源前缀。
    /// 源没有首页能力时返回错误，不伪造空首页。
    pub fn custom_home(&self, source_id: &str) -> Result<crate::models::HomeFeed> {
        let entry = self.source_entry(source_id)?;
        let mut feed = entry
            .source
            .home_feed()?
            .ok_or_else(|| MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: format!("媒体源 {source_id} 没有首页能力"),
                retryable: false,
            })?;
        for section in &mut feed.sections {
            section.id = qualify(&entry.id, &section.id);
            section.more_id = qualify_opt(&entry.id, section.more_id.take());
            qualify_items(&entry.id, &mut section.items);
        }
        Ok(feed)
    }

    /// 单个已连接源的 v2 动态筛选定义；选项值不是条目 ID，无需加前缀。
    pub fn custom_filters(&self, source_id: &str) -> Result<Vec<crate::models::FilterDefinition>> {
        let entry = self.source_entry(source_id)?;
        entry
            .source
            .filter_definitions()?
            .ok_or_else(|| MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: format!("媒体源 {source_id} 没有筛选能力"),
                retryable: false,
            })
    }

    /// 按浏览范围及已选条件取筛选定义；scope 必须属于同一个已连接源。
    pub fn custom_filters_scoped(
        &self,
        source_id: &str,
        scope_id: Option<&str>,
        query: &ListQuery,
    ) -> Result<Vec<crate::models::FilterDefinition>> {
        let entry = self.source_entry(source_id)?;
        let scope = match scope_id.filter(|scope| !scope.is_empty()) {
            Some(scope) => {
                let (scope_entry, raw) = self.route(scope)?;
                if scope_entry.id != entry.id {
                    return Err(MediaError::Other("筛选范围不属于该媒体源".into()));
                }
                Some(raw)
            }
            None => None,
        };
        entry
            .source
            .filter_definitions_scoped(scope, query)?
            .ok_or_else(|| MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: format!("媒体源 {source_id} 没有筛选能力"),
                retryable: false,
            })
    }

    fn source_entry(&self, source_id: &str) -> Result<&Entry> {
        self.entries
            .iter()
            .find(|entry| entry.id == source_id)
            .ok_or_else(|| MediaError::Other(format!("没有这个媒体源：{source_id}")))
    }

    pub fn items(
        &self,
        library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let (entry, raw) = self.route(library_id)?;
        let mut paged = entry.source.items(raw, page, page_size, query)?;
        qualify_items(&entry.id, &mut paged.items);
        Ok(paged)
    }

    /// 随机播放：从库顶层条目里均匀随机挑一条可播的。
    ///
    /// Emby / Jellyfin 的标准接口没有服务端随机播放端点（官方客户端的
    /// 「shuffle」也是取回列表后在客户端随机），所以随机做在客户端。但**不能**分页
    /// 拉完整库再挑：大库就是十来次串行请求，点一下按钮要等十几秒才弹播放窗。
    /// 改成「探页 + 随机页」：先拉第 1 页拿 total，再在 1..总页数 里随机抽一页拉，
    /// 页内均匀随机；抽到的页全是目录就再抽（最多 3 次），最后兜底第 1 页。
    /// 正常情况两次请求出结果。
    pub fn shuffle_pick(&self, library_id: &str) -> Result<MediaItem> {
        const PAGE_SIZE: i32 = 100;
        const MAX_PROBE: i32 = 3;
        let query = ListQuery::default();
        let first = self.items(library_id, 1, PAGE_SIZE, &query)?;
        let first_has_more = first.has_more();
        let first_total = first.total;
        let first_pool: Vec<MediaItem> = first
            .items
            .into_iter()
            .filter(|item| is_playable_kind(item.kind))
            .collect();
        if !first_has_more {
            return pick_random(&first_pool).ok_or_else(no_playable_err);
        }
        let total_pages = (((first_total as i64) + PAGE_SIZE as i64 - 1)
            / PAGE_SIZE as i64)
            .clamp(1, 1000) as i32;
        let mut seed = shuffle_seed();
        for _ in 0..MAX_PROBE {
            let page = 1 + (xorshift64(&mut seed) % total_pages as u64) as i32;
            let pool: Vec<MediaItem> = if page == 1 {
                first_pool.clone()
            } else {
                self.items(library_id, page, PAGE_SIZE, &query)?
                    .items
                    .into_iter()
                    .filter(|item| is_playable_kind(item.kind))
                    .collect()
            };
            if let Some(item) = pick_random(&pool) {
                return Ok(item);
            }
        }
        pick_random(&first_pool).ok_or_else(no_playable_err)
    }

    /// 某个库可用的风格列表，id 与 [`ListQuery::genre`] 对得上。
    pub fn genres(&self, scope_id: &str) -> Result<Vec<Genre>> {
        let (entry, raw) = self.route(scope_id)?;
        entry.source.genres(raw)
    }

    // 服务端响应短缓存；云盘每次查本地索引，匹配修改无需等缓存过期。
    fn search_entry(&self, entry: &Entry, query: &str) -> Result<Vec<MediaItem>> {
        if entry.cloud() || query.trim().is_empty() { return entry.source.search(query); }
        let key = (entry.id.clone(), query.trim().to_lowercase());
        if let Ok(map) = self.searches.lock() {
            if let Some((_, hits)) = map.get(&key).filter(|(at, _)| at.elapsed() < SEARCH_TTL) {
                return Ok(hits.clone());
            }
        }
        let hits = entry.source.search(query)?;
        if hits.len() <= 500 {
            if let Ok(mut map) = self.searches.lock() {
                if self.cache_writable() {
                    if map.len() >= CACHE_LIMIT { map.clear(); }
                    map.insert(key, (Instant::now(), hits.clone()));
                }
            }
        }
        Ok(hits)
    }

    /// 跨源关键词搜索：各源并发，只按无冲突的外部作品标识去重，
    /// 同一部片只留一条，其余来源挂在 `sources` 里供界面切换。
    ///
    /// 选主源：有进度 > 用户设的源顺序（`entries` 顺序）> 分辨率。
    /// 某个源失败只进 `failed`，不影响其它源；全失败才返回错误。
    pub fn search(&self, query: &str) -> Result<SearchResult> {
        let mut failed = Vec::new();
        let mut groups: Vec<Group> = Vec::new();

        // 并发跑，一个源卡住不拖慢整次搜索。
        let labels: Vec<(usize, String, String)> = self
            .entries
            .iter()
            .enumerate()
            .map(|(priority, entry)| {
                (priority, entry.id.clone(), entry.source.name().to_string())
            })
            .collect();

        // 同时最多 COLLECT_CONCURRENCY 个源在问，但不再按块等齐：一个慢源
        // 只占住自己那个槽位，其它槽位空出来就立刻跑后面的源（以前按 4 个
        // 一批、每批等最慢的那个，源多时是「最慢源之和」而不是「最慢一个」）。
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        let results: Vec<_> = std::thread::scope(|scope| {
            let handles: Vec<_> = self
                .entries
                .iter()
                .map(|entry| {
                    let gate = &gate;
                    scope.spawn(move || {
                        let _permit = gate.enter();
                        self.search_entry(entry, query)
                    })
                })
                .collect();
            handles.into_iter().map(|h| h.join()).collect()
        });

        for (joined, (priority, source_id, source_name)) in results.into_iter().zip(labels) {
            match joined {
                Ok(Ok(items)) => {
                    for mut item in items {
                        // 命中的是集 / 季：按父级归并成一部剧。
                        promote_episode(&mut item);
                        qualify_items(&source_id, std::slice::from_mut(&mut item));

                        let candidate = Candidate {
                            source_id: source_id.clone(),
                            source_name: source_name.clone(),
                            priority,
                            item,
                        };
                        let key = GroupKey::of(&candidate.item);
                        let found = groups.iter_mut().position(|group| group.key.absorb(&key));
                        match found {
                            Some(index) => groups[index].push(candidate),
                            None => groups.push(Group::new(key, candidate)),
                        }
                    }
                }
                Ok(Err(err)) => failed.push(SourceFailure {
                    source_id,
                    source_name,
                    error: err.to_string(),
                }),
                // 某个源的搜索线程 panic 了：不能当成「没有结果」，
                // 否则用户看到的是「本服务器没有这部片」。
                Err(_) => failed.push(SourceFailure {
                    source_id,
                    source_name,
                    error: "搜索时源内部错误".to_string(),
                }),
            }
        }

        if groups.is_empty() && !failed.is_empty() {
            let message = failed
                .iter()
                .map(|f| format!("{}：{}", f.source_name, f.error))
                .collect::<Vec<_>>()
                .join("；");
            return Err(MediaError::Other(format!("所有源都搜索失败：{message}")));
        }

        // 组内选主；组间有进度的在前，其余保持源返回顺序（稳定排序）。
        for group in &mut groups {
            group.sort();
        }
        groups.sort_by(|a, b| b.has_progress().cmp(&a.has_progress()));

        let items = groups
            .into_iter()
            .map(Group::finish)
            .take(120)
            .collect();

        Ok(SearchResult { items, failed })
    }

    pub fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let (entry, raw) = self.route(parent_id)?;
        let mut paged = entry.source.children(raw, page, page_size, query)?;
        qualify_items(&entry.id, &mut paged.items);
        Ok(paged)
    }

    pub fn live_programmes(&self, channel_id: &str, refresh: bool) -> Result<Vec<LiveProgramme>> {
        let (entry, raw) = self.route(channel_id)?;
        let mut list = entry.source.live_programmes(raw, refresh)?;
        for programme in &mut list {
            programme.id = qualify(&entry.id, &programme.id);
            programme.play_item_id = qualify_opt(&entry.id, programme.play_item_id.take());
            programme.poster_path = qualify_opt(&entry.id, programme.poster_path.take());
        }
        Ok(list)
    }

    pub fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        let (entry, raw) = self.route(item_id)?;
        if !entry.cloud() {
            if let Some(hit) = self.cached_detail(item_id) {
                return Ok(hit);
            }
        }
        let mut detail = entry.source.detail(raw)?;

        detail.id = qualify(&entry.id, &detail.id);
        detail.poster_path = qualify_opt(&entry.id, detail.poster_path);
        detail.backdrop_path = qualify_opt(&entry.id, detail.backdrop_path);
        detail.logo_path = qualify_opt(&entry.id, detail.logo_path);
        detail.play_item_id = qualify_opt(&entry.id, detail.play_item_id);
        detail.next_item_id = qualify_opt(&entry.id, detail.next_item_id);
        detail.parent_id = qualify_opt(&entry.id, detail.parent_id);
        detail.single_child_id = qualify_opt(&entry.id, detail.single_child_id);
        detail.series_id = qualify_opt(&entry.id, detail.series_id);

        if !entry.cloud() {
            self.store_detail(item_id, &detail);
        }
        Ok(detail)
    }

    /// 当前资源始终保留。其他条目必须有一致的外部作品身份。
    pub fn item_sources(&self, item_id: &str) -> Result<Vec<ItemSource>> {
        self.discover_versions(item_id)
    }

    /// 详情页「媒体信息」。条目 id 可能带源前缀，这里去掉再交给适配器。
    pub fn media_info(&self, item_id: &str) -> Result<MediaInfo> {
        if let Some(hit) = self.cached_info(item_id) {
            return Ok(hit);
        }

        let (entry, raw) = self.route(item_id)?;
        let info = entry.source.media_info(raw)?;
        self.store_info(item_id, &info);
        Ok(info)
    }

    /// 详情页一次取全：媒体信息 + 播放源。播放源里的 id / 海报同样加源前缀。
    pub fn media_bundle(&self, item_id: &str) -> Result<crate::models::MediaBundle> {
        let (entry, raw) = self.route(item_id)?;

        // 轨道清单 30 分钟内不变：命中就只取播放源（续播点每次都要新的）。
        if entry.cloud() {
            return Ok(crate::models::MediaBundle { info: None, play: None });
        }
        let cached_info = self.cached_info(item_id);
        let mut bundle = if cached_info.is_some() {
            crate::models::MediaBundle {
                info: None,
                play: entry.source.play_source(raw).ok(),
            }
        } else {
            entry.source.media_bundle(raw)?
        };

        if let Some(info) = bundle.info.as_ref() {
            self.store_info(item_id, info);
        } else if cached_info.is_some() {
            bundle.info = cached_info;
        }

        if let Some(play) = bundle.play.as_mut() {
            play.item_id = qualify(&entry.id, &play.item_id);
            play.poster_path = qualify_opt(&entry.id, play.poster_path.take());
        }

        Ok(bundle)
    }

    /// 某个演职人员的作品。
    pub fn person_works(&self, person_id: &str) -> Result<Vec<MediaItem>> {
        let (entry, raw) = self.route(person_id)?;
        let mut items = entry.source.person_works(raw)?;

        // 和列表/搜索一样把 id、parent_id、海报都加源前缀：壳点「演员作品」时
        // 直接把这个 id 交给 detail()，没有前缀会在路由处报「缺少源前缀」。
        qualify_items(&entry.id, &mut items);

        Ok(items)
    }

    /// 演职人员；头像路径也要加源前缀，界面才知道去哪取图。
    pub fn people(&self, item_id: &str) -> Result<Vec<Person>> {
        let (entry, raw) = self.route(item_id)?;
        let mut people = entry.source.people(raw)?;

        for person in &mut people {
            person.image_path = qualify_opt(&entry.id, person.image_path.take());
            if !person.id.is_empty() {
                person.id = qualify(&entry.id, &person.id);
            }
        }

        Ok(people)
    }

    pub fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        let (entry, raw) = self.route(item_id)?;
        if entry.offline { return Err(MediaError::Other("网盘离线，请重新连接后播放".into())); }
        let mut play = entry.source.play_source(raw)?;

        play.item_id = qualify(&entry.id, &play.item_id);
        play.poster_path = qualify_opt(&entry.id, play.poster_path);

        Ok(play)
    }

    /// 进度只回写到**播放的那个源**，不做跨源同步（ARCHITECTURE §1.2）。
    pub fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        let result = entry.source.report_progress(raw, position, duration);
        if result.is_ok() {
            self.invalidate_progress_source(Self::source_of(item_id));
        }
        result
    }

    /// 播放结束 / 关窗：给服务端一次「停了」的信号（Emby 靠它落 UserData）。
    pub fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        let result = entry.source.report_stopped(raw, position, duration);
        if result.is_ok() {
            self.invalidate_progress_source(Self::source_of(item_id));
        }
        result
    }

    /// 收藏 / 取消收藏。
    pub fn set_favorite(&self, item_id: &str, favorite: bool) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        let result = entry.source.set_favorite(raw, favorite);
        if result.is_ok() {
            self.invalidate_detail(item_id);
        }
        result
    }

    /// 标记已观看 / 未观看。
    pub fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        let result = entry.source.set_watched(raw, watched);
        if result.is_ok() {
            self.invalidate_detail(item_id);
            self.invalidate_source_searches(Self::source_of(item_id));
        }
        result
    }

    /// 移除观看记录。
    pub fn remove_play_record(&self, item_id: &str) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        entry.source.remove_play_record(raw)
    }

    /// 合并所有源的收藏列表，按源顺序排列。
    /// 逐源收集是并发的（带 [`COLLECT_CONCURRENCY`] 闸门），与 [`Self::records`] 同口径：
    /// 输出按源顺序、条目 id 加源前缀；单源失败只跳过它，全部失败才报错；
    /// 瞬时错误退避后自动重试一次。以前逐源串行，多收藏源时首屏收藏要等所有源问完。
    pub fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        Self::favorites_on(&self.entries, page, page_size)
    }

    /// [`MediaHub::favorites`] 的本体：作用在 entries 快照上，供 FFI 在读锁外调用。
    pub(crate) fn favorites_on(
        entries: &[Entry],
        page: i32,
        page_size: i32,
    ) -> Result<Paged<MediaItem>> {
        // 每源并发取一页收藏：fetch 包成 (total, items) 一并交回，map 里做源前缀。
        // collect 的错误口径与串行版一致：只有全部源失败才返回 Err。
        let collected = Self::collect_on(
            entries,
            |entry| {
                let paged = entry.source.favorites(page, page_size)?;
                Ok(vec![(paged.total, paged.items)])
            },
            |entry, (total, mut items)| {
                qualify_items(&entry.id, &mut items);
                (total, items)
            },
        )?;

        let mut items = Vec::new();
        let mut total = 0i64;
        for (source_total, list) in collected {
            total += source_total;
            items.extend(list);
        }

        Ok(Paged {
            items,
            total,
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    /// 合并所有源的播放记录，按最近播放倒序。
    /// 逐源收集是并发的（带 [`COLLECT_CONCURRENCY`] 闸门）；打平时保持源顺序
    /// （稳定排序，与串行版一致）。瞬时错误退避后自动重试一次（见 [`is_transient`]）。
    pub fn records(&self) -> Result<Vec<PlayRecord>> {
        Self::records_on(&self.entries)
    }

    /// [`MediaHub::records`] 的本体：作用在 entries 快照上，供 FFI 在读锁外调用。
    pub(crate) fn records_on(entries: &[Entry]) -> Result<Vec<PlayRecord>> {
        let mut merged = Self::collect_on(
            entries,
            |entry| entry.source.records(),
            |entry, mut record| {
                record.item_id = qualify(&entry.id, &record.item_id);
                // 续播要拿 parent_id / series_id 去列选集：不加前缀核心不认。
                record.parent_id = qualify_opt(&entry.id, record.parent_id);
                record.series_id = qualify_opt(&entry.id, record.series_id);
                record.poster_path = qualify_opt(&entry.id, record.poster_path);
                // 横版剧照和海报一样要带源前缀，否则 image_source 在路由处失败，
                // 继续观看卡只剩渐变占位（2026-12-09 实测）。
                record.backdrop_path = qualify_opt(&entry.id, record.backdrop_path);
                record
            },
        )?;

        merged.sort_by(|a, b| b.last_played.unwrap_or(0).cmp(&a.last_played.unwrap_or(0)));
        Ok(merged)
    }

    pub fn image_source(&self, path: &str) -> Result<ImageSource> {
        if let Some(object_id) = sync_object_id(path) {
            return sync_object_image(object_id);
        }
        let (entry, raw) = self.route(path)?;
        entry.source.image_source(raw)
    }

    /// 带显示宽度的图片地址：飞牛走 `?w=`，Emby / Jellyfin 走 `maxWidth`。
    pub fn image_source_sized(&self, path: &str, width: u32) -> Result<ImageSource> {
        if let Some(object_id) = sync_object_id(path) {
            return sync_object_image(object_id);
        }
        let (entry, raw) = self.route(path)?;
        entry.source.image_source_sized(raw, width)
    }

    /// 源类型（local / strm / emby …）；用于判断某源进度是否由本机统一记录负责。
    pub fn source_kind(&self, source_id: &str) -> Option<&'static str> {
        self.entries.iter().find(|entry| entry.id == source_id).map(|entry| entry.source.kind())
    }

    /// 已连接源的实例（已登录的适配器）。给统计刷新复用：另起实例重新登录
    /// 会把同 DeviceId 下正在浏览的 token 顶掉（见 [`crate::stats::refresh_with`]）。
    pub fn source_instance(&self, source_id: &str) -> Option<&dyn MediaSource> {
        self.entries
            .iter()
            .find(|entry| entry.id == source_id)
            .map(|entry| entry.source.as_ref())
    }

    /// 已连接源实例的**所有权句柄**：给「读锁内只查实例、放锁再联网」的
    /// FFI 路径（统计刷新）用。读锁覆盖网络会把建连 `push_source` 的写锁
    /// convoy 卡住——顶栏刷新后整页状态点全灰就是这条链路；实例由 `Arc`
    /// 持有，放锁后生命周期不受影响。
    pub fn source_instance_owned(&self, source_id: &str) -> Option<Arc<dyn MediaSource>> {
        self.entries
            .iter()
            .find(|entry| entry.id == source_id)
            .map(|entry| Arc::clone(&entry.source))
    }

    /// 读锁内取一份「脱离外层锁」的浅快照：entries 克隆一份（id + 适配器 `Arc`
    /// + offline 标志），缓存句柄共享同一个 `Arc<Mutex<_>>`，随后立刻放外层读锁。
    /// 所有会联网 / 读磁盘的方法都在快照上跑，绝不能在外层读锁内做网络 I/O：
    /// 读锁覆盖网络会把建连 `push_source` 要的写锁 convoy 卡住，服务器卡片一直
    /// 「正在连接…」。快照是时间点视图，与读锁内查询口径一致；适配器由 `Arc`
    /// 持有，放锁后生命周期不受影响。
    pub(crate) fn snapshot(&self) -> MediaHub {
        let epoch = self.snapshot_epoch.unwrap_or_else(|| {
            self.cache_epoch
                .load(std::sync::atomic::Ordering::SeqCst)
        });
        MediaHub {
            entries: self.entries.clone(),
            details: Arc::clone(&self.details),
            infos: Arc::clone(&self.infos),
            searches: Arc::clone(&self.searches),
            identities: Arc::clone(&self.identities),
            cache_epoch: Arc::clone(&self.cache_epoch),
            snapshot_epoch: Some(epoch),
        }
    }

    /// 只抄 entries（不带缓存句柄），给 [`MediaHub::libraries_on`] 等纯 `entries`
    /// 静态收集路径用。语义同 [`MediaHub::snapshot`]；新代码优先 `snapshot()`。
    #[allow(dead_code)]
    pub(crate) fn entries_snapshot(&self) -> Vec<Entry> {
        self.entries.clone()
    }

    /// 内容身份：优先被详情缓存过的 TMDB/季集；本地/STRM/网盘可即时取一次详情。
    /// 服务端源不在进度上报热路径上联网，拿不到详情时退回来源条目身份。
    pub fn content_identity(&self, item_id: &str) -> ContentIdentity {
        if let Ok(map) = self.identities.lock() {
            if let Some((at, identity)) = map.get(item_id) {
                if at.elapsed() < IDENTITY_TTL {
                    return identity.clone();
                }
            }
        }
        let Ok((entry, raw)) = self.route(item_id) else {
            return ContentIdentity {
                content_key: format!("src:{item_id}"),
                ..ContentIdentity::default()
            };
        };
        let detail = match self.cached_detail(item_id) {
            Some(detail) => Some(detail),
            None if local_progress_kind(entry.source.kind()) => {
                entry.source.detail(raw).ok().map(|mut detail| {
                    detail.id = qualify(&entry.id, &detail.id);
                    detail.poster_path = qualify_opt(&entry.id, detail.poster_path);
                    detail.backdrop_path = qualify_opt(&entry.id, detail.backdrop_path);
                    detail.logo_path = qualify_opt(&entry.id, detail.logo_path);
                    detail.play_item_id = qualify_opt(&entry.id, detail.play_item_id);
                    detail.next_item_id = qualify_opt(&entry.id, detail.next_item_id);
                    detail.parent_id = qualify_opt(&entry.id, detail.parent_id);
                    detail.single_child_id = qualify_opt(&entry.id, detail.single_child_id);
                    detail.series_id = qualify_opt(&entry.id, detail.series_id);
                    detail
                })
            }
            None => None,
        };
        let identity = match detail {
            Some(detail) => {
                let tmdb = detail.tmdb_id.as_deref().map(str::trim).filter(|value| !value.is_empty());
                let season = detail.season_number.unwrap_or(0).max(0) as u32;
                let episode = detail.episode_number.unwrap_or(0).max(0) as u32;
                let content_key = match detail.kind {
                    MediaKind::Movie if tmdb.is_some() => format!("tmdb:movie:{}", tmdb.unwrap_or("")),
                    MediaKind::Episode if tmdb.is_some() && season > 0 && episode > 0 => {
                        format!("tmdb:tv:{}:s{season}:e{episode}", tmdb.unwrap_or(""))
                    }
                    _ => format!("src:{item_id}"),
                };
                ContentIdentity {
                    content_key,
                    title: detail.title.clone(),
                    series_title: String::new(),
                    season,
                    episode,
                }
            }
            None => ContentIdentity {
                content_key: format!("src:{item_id}"),
                ..ContentIdentity::default()
            },
        };
        if let Ok(mut map) = self.identities.lock() {
            if self.cache_writable() {
                if map.len() >= CACHE_LIMIT {
                    map.clear();
                }
                map.insert(item_id.to_owned(), (Instant::now(), identity.clone()));
            }
        }
        identity
    }

    // —— 内部 ——

    fn route<'a, 'b>(&'a self, qualified: &'b str) -> Result<(&'a Entry, &'b str)> {
        let (source_id, raw) = split(qualified)?;
        let entry = self
            .entries
            .iter()
            .find(|e| e.id == source_id)
            .ok_or_else(|| MediaError::Other(format!("没有这个媒体源：{source_id}")))?;

        Ok((entry, raw))
    }

    /// 对每个源**并发**跑一次，把结果按 `map` 转成对外形状；跳过失败的源。
    ///
    /// 语义与串行版一致：
    /// - 输出按源顺序（`entries` 顺序）排列，源内条目保持源返回的顺序，
    ///   与哪个源先连完无关；
    /// - 单源失败只跳过它，全部失败才报错（报最后一个失败源的错，按源顺序）；
    /// - worker 线程 panic 按该源失败处理（与 `search()` 同口径），不拖垮其它源。
    ///
    /// 并发受 [`COLLECT_CONCURRENCY`] 闸门限制：源多时分批问服务器。
    /// 瞬时错误（限流 / 设备上限 / 连接抖动类，分类表见 [`is_transient`]）
    /// 退避 [`RETRY_BACKOFF`] 后自动重试一次：成功照常回填，仍失败按最后
    /// 一次的错误上报；退避期间不占闸门槽位。
    fn collect<T, U, F, M>(&self, fetch: F, map: M) -> Result<Vec<U>>
    where
        T: Send,
        F: Fn(&Entry) -> Result<Vec<T>> + Sync,
        M: Fn(&Entry, T) -> U,
    {
        // 闸门：同时问的源不超过 COLLECT_CONCURRENCY 个（std 没有稳定的
        // Semaphore，复用 ffi 里 Mutex + Condvar 凑的计数闸门）。
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        self.collect_with(&gate, fetch, map)
    }

    /// [`collect`] 的本体。闸门由调用方传入：单测用小闸门钉死
    /// 「退避期间释放槽位」，正常路径传 [`COLLECT_CONCURRENCY`] 的。
    fn collect_with<T, U, F, M>(
        &self,
        gate: &crate::ffi::Gate,
        fetch: F,
        map: M,
    ) -> Result<Vec<U>>
    where
        T: Send,
        F: Fn(&Entry) -> Result<Vec<T>> + Sync,
        M: Fn(&Entry, T) -> U,
    {
        Self::collect_with_on(&self.entries, gate, fetch, map)
    }

    /// [`collect_with`] 的本体：除成功项外同时带回各源失败清单（entries 顺序）
    /// 与最后一个失败源的原始错误。成功项为空时 [collect_with] 按原口径上抛
    /// 该错误；有成功项时失败源仍跳过（不拖垮整表），但原因不再消失——
    /// 带失败清单的口径（如 [`MediaHub::libraries_with_errors`]）可展示给界面。
    fn collect_with_failures<T, U, F, M>(
        &self,
        gate: &crate::ffi::Gate,
        fetch: F,
        map: M,
    ) -> Collected<U>
    where
        T: Send,
        F: Fn(&Entry) -> Result<Vec<T>> + Sync,
        M: Fn(&Entry, T) -> U,
    {
        Self::collect_with_failures_on(&self.entries, gate, fetch, map)
    }

    /// 逐源并发收集的本体：作用在传入的 `entries` 快照上，不依赖 `&self`。
    /// FFI 的列表 / 记录 / 收藏路径先在**读锁内**抄快照、再在**锁外**调它联网
    /// （见 [`MediaHub::entries_snapshot`]），避免读锁覆盖网络把建连 `push_source`
    /// 要的写锁 convoy 卡住——卡片一直「正在连接…」就是这条链路。
    pub(crate) fn collect_with_failures_on<T, U, F, M>(
        entries: &[Entry],
        gate: &crate::ffi::Gate,
        fetch: F,
        map: M,
    ) -> Collected<U>
    where
        T: Send,
        F: Fn(&Entry) -> Result<Vec<T>> + Sync,
        M: Fn(&Entry, T) -> U,
    {
        // 按源下标回填槽位：无论哪个源先返回，输出顺序都与串行版一致。
        let mut slots: Vec<Option<Result<Vec<T>>>> =
            (0..entries.len()).map(|_| None).collect();

        // 收成引用再进线程闭包：闭包只借 fetch，不按值捕获泛型参数。
        let fetch = &fetch;

        std::thread::scope(|scope| {
            let handles: Vec<_> = entries
                .iter()
                .enumerate()
                .map(|(index, entry)| {
                    scope.spawn(move || {
                        let mut attempt = 0;
                        loop {
                            // 每次尝试占一个闸门槽位；permit 在块尾 drop，
                            // 所以退避等待发生在槽位释放之后，下一轮重新 enter。
                            let result = {
                                let _permit = gate.enter();
                                fetch(entry)
                            };
                            if let Err(err) = &result {
                                if is_transient(err) && attempt < RETRY_LIMIT {
                                    attempt += 1;
                                    std::thread::sleep(RETRY_BACKOFF);
                                    continue;
                                }
                            }
                            return (index, result);
                        }
                    })
                })
                .collect();

            for handle in handles {
                // panic 的源留空槽，下面按失败处理。panic 不受重试影响：
                // 重试只看返回的 Err，unwind 直接跳过整个循环。
                if let Ok((index, result)) = handle.join() {
                    slots[index] = Some(result);
                }
            }
        });

        let mut out = Vec::new();
        let mut failures = Vec::new();
        let mut last_error = None;
        for (index, entry) in entries.iter().enumerate() {
            match slots[index].take() {
                Some(Ok(list)) => out.extend(list.into_iter().map(|item| map(entry, item))),
                Some(Err(err)) => {
                    failures.push(SourceFailure {
                        source_id: entry.id.clone(),
                        source_name: entry.source.name().to_string(),
                        error: err.to_string(),
                    });
                    last_error = Some(err);
                }
                None => {
                    let err = MediaError::Other("源内部错误".into());
                    failures.push(SourceFailure {
                        source_id: entry.id.clone(),
                        source_name: entry.source.name().to_string(),
                        error: err.to_string(),
                    });
                    last_error = Some(err);
                }
            }
        }

        Collected {
            items: out,
            failures,
            last_error,
        }
    }

    /// 自建闸门的 [`collect_with_on`]：正常路径用 [`COLLECT_CONCURRENCY`]。
    pub(crate) fn collect_on<T, U, F, M>(
        entries: &[Entry],
        fetch: F,
        map: M,
    ) -> Result<Vec<U>>
    where
        T: Send,
        F: Fn(&Entry) -> Result<Vec<T>> + Sync,
        M: Fn(&Entry, T) -> U,
    {
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        Self::collect_with_on(entries, &gate, fetch, map)
    }

    /// [`collect_on`] 的本体（闸门由调用方传入）。
    pub(crate) fn collect_with_on<T, U, F, M>(
        entries: &[Entry],
        gate: &crate::ffi::Gate,
        fetch: F,
        map: M,
    ) -> Result<Vec<U>>
    where
        T: Send,
        F: Fn(&Entry) -> Result<Vec<T>> + Sync,
        M: Fn(&Entry, T) -> U,
    {
        let collected = Self::collect_with_failures_on(entries, gate, fetch, map);
        if collected.items.is_empty() {
            if let Some(err) = collected.last_error {
                return Err(err);
            }
        }
        Ok(collected.items)
    }
}

/// 瞬时网络错误的文本标记：只在 reqwest 错误链的**最深层原因**里匹配。
///
/// `http_error()` 会把 reqwest 错误拍平成 `http error: a <- b <- c`，顶层带
/// 完整 URL——URL 里恰好含 timeout 之类的词时会误判（同
/// `sync::http::source_chain_is_tls` 注释里踩过的坑），所以只认最后一段。
const TRANSIENT_NETWORK_MARKERS: [&str; 3] =
    ["connection refused", "timed out", "connection reset"];

/// 是不是值得重试一次的「瞬时错误」（配合 [`RETRY_LIMIT`] / [`RETRY_BACKOFF`]）。
///
/// 分类表（按真服务器实测见过的错误形态归纳；判错靠 code / 结构化字段，
/// 只有 reqwest 拍平文本是退而求其次的字符串匹配）：
///
/// | 错误形态 | 分类 | 依据 |
/// | --- | --- | --- |
/// | `Api` 429 / 502 / 503 / 504 | 瞬时 | 标准限流 / 网关瞬时码 |
/// | `Api` 403 且 msg 含 LOGIN_DEVICE_LIMIT 或「设备上限」 | 瞬时 | emby 实测：设备上限，旧会话过期即恢复 |
/// | `Api` -8 | 瞬时 | fnos 实测：并发登录限流码（Too many request） |
/// | `Provider { retryable: true }` | 瞬时 | 适配器显式标注可重试 |
/// | `Http` 超时 / 连接类（TLS 证书链除外）/ 429 类状态 | 瞬时 | reqwest 结构化判断 |
/// | `Other` 以 `http error: ` 开头且最深层原因含 connection refused / timed out / connection reset | 瞬时 | 拍平后的 reqwest 错误（见上） |
/// | 其余 `Api`（401 / 404 / 500 / 0 解析错误 / 其它业务码） | 永久 | 认证、权限、不存在、解析错误，重试不会变好 |
/// | `Provider { retryable: false }` / `Json` / 其它 `Other`（源类型不支持、路径找不到等） | 永久 | 配置 / 环境错误，需人工介入 |
///
/// 取舍说明：
/// - 403 只认设备上限标记：其余 403 是认证 / 权限问题，重试纯浪费；
/// - 500 不重试：可能是确定性服务端 bug，429/502/503/504 才是约定俗成的
///   可重试类（常带 Retry-After）；
/// - DNS 失败算永久：多半是地址配错；`Http` 分支的 `is_connect()` 会把它
///   圈进瞬时，但当前所有源的 reqwest 错误都经 `http_error()` 拍平成
///   `Other`，`Http` 分支实际到不了，属防御性保留。
fn is_transient(err: &MediaError) -> bool {
    match err {
        MediaError::Provider {
            retryable: true, ..
        } => true,
        MediaError::Provider {
            retryable: false,
            ..
        } => false,
        MediaError::Custom { retryable, .. } => *retryable,
        MediaError::Api { code, msg } => {
            matches!(code, 429 | 502 | 503 | 504)
                || *code == -8
                || (*code == 403
                    && (msg.contains("LOGIN_DEVICE_LIMIT") || msg.contains("设备上限")))
        }
        MediaError::Http(error) => {
            if error.is_timeout() {
                return true;
            }
            if error
                .status()
                .is_some_and(|status| matches!(status.as_u16(), 429 | 502 | 503 | 504))
            {
                return true;
            }
            // 连接类（connection refused 等）可重试；TLS 证书链是配置错误，
            // 与 sync::http 的 classify 同一排除口径。
            error.is_connect() && !crate::sync::http::source_chain_is_tls(error)
        }
        MediaError::Other(msg) => {
            let Some(rest) = msg.strip_prefix("http error: ") else {
                return false;
            };
            // 只认最深层原因（最后一个 " <- " 之后），避开 URL 关键词误伤。
            let deepest = rest.rsplit_once(" <- ").map_or(rest, |(_, tail)| tail);
            let lower = deepest.to_ascii_lowercase();
            TRANSIENT_NETWORK_MARKERS
                .iter()
                .any(|marker| lower.contains(*marker))
        }
        MediaError::Json(_) => false,
    }
}

/// 登录失败的归类：认证类（密码不对 / 令牌失效 / 无权限）。
///
/// [`login_one`] 汇总多线路失败时靠它把认证失败和连接失败分开：全认证失败
/// 说「都登录失败」，混合时两类都报；不再把密码错一律归并成「连不上」。
/// 判类靠 code / 结构化字段（与 [`is_transient`] 同一口径），不解析文本。
fn login_error_is_auth(err: &MediaError) -> bool {
    match err {
        // 401 / 403 是标准认证 / 权限码；-2 是飞牛信封的 Auth Failed。
        MediaError::Api { code, .. } => matches!(code, 401 | 403 | -2),
        MediaError::Provider { code, .. } => code.contains("AUTH"),
        MediaError::Custom { code, .. } => code.contains("AUTH"),
        _ => false,
    }
}

/// 已连接的源。
#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceInfo {
    pub id: String,
    pub name: String,
    pub kind: String,
}

fn qualify(source_id: &str, id: &str) -> String {
    if id.is_empty() {
        return String::new();
    }
    format!("{source_id}{SEP}{id}")
}

fn qualify_opt(source_id: &str, value: Option<String>) -> Option<String> {
    value.map(|v| qualify(source_id, &v))
}

fn split(qualified: &str) -> Result<(&str, &str)> {
    qualified
        .split_once(SEP)
        .filter(|(source, raw)| !source.is_empty() && !raw.is_empty())
        .ok_or_else(|| MediaError::Other(format!("条目 id 缺少源前缀：{qualified}")))
}

fn qualify_items(source_id: &str, items: &mut [MediaItem]) {
    for item in items {
        item.id = qualify(source_id, &item.id);
        item.source_id = source_id.to_owned();
        item.parent_id = qualify_opt(source_id, item.parent_id.take());
        item.single_child_id = qualify_opt(source_id, item.single_child_id.take());
        item.poster_path = qualify_opt(source_id, item.poster_path.take());
        item.backdrop_path = qualify_opt(source_id, item.backdrop_path.take());
    }
}

// —— 搜索结果去重 ——

/// 一次搜索里，同一个源给的一条候选。
struct Candidate {
    item: MediaItem,
    source_id: String,
    source_name: String,
    /// 源在配置里的顺序，小的优先。
    priority: usize,
}

struct GroupKey {
    id: String,
    tmdb: Option<u64>,
    imdb: Option<String>,
    year: Option<i32>,
    kind: MediaKind,
    episodes: Option<i32>,
}

impl GroupKey {
    fn of(item: &MediaItem) -> Self {
        Self::new(&item.id, item.kind, &item.tmdb_id, &item.imdb_id, item.year, item.episode_count)
    }

    fn new(id: &str, kind: MediaKind, tmdb: &Option<String>, imdb: &Option<String>,
           year: Option<i32>, episodes: Option<i32>) -> Self {
        let tmdb = tmdb.as_deref().and_then(|s| s.parse::<u64>().ok()).filter(|v| *v != 0);
        let imdb = imdb.as_ref().filter(|s| s.strip_prefix("tt").is_some_and(|n|
            n.len() >= 7 && n.bytes().all(|b| b.is_ascii_digit()))).cloned();
        Self { id: id.into(), kind, tmdb, imdb, year, episodes }
    }

    fn matches(&self, other: &Self) -> bool {
        // 同源同条目 id 就是同一条目。搜索把多集归并到同一个父级后，
        // 各集自带的年份等字段可能不同，不能因此拆成多个组，否则结果里会出现重复 id。
        if !self.id.is_empty() && self.id == other.id {
            return true;
        }
        if self.kind != other.kind { return false; }
        compatible(self.year, other.year)
            && compatible(self.episodes, other.episodes)
            && compatible(self.tmdb, other.tmdb)
            && compatible(self.imdb.as_deref(), other.imdb.as_deref())
            && matches!(self.kind, MediaKind::Movie | MediaKind::Series)
            && ((self.tmdb.is_some() && self.tmdb == other.tmdb)
                || (self.imdb.is_some() && self.imdb == other.imdb))
    }

    fn absorb(&mut self, other: &Self) -> bool {
        if !self.matches(other) { return false; }
        self.year = self.year.or(other.year);
        self.episodes = self.episodes.or(other.episodes);
        self.tmdb = self.tmdb.or(other.tmdb);
        if self.imdb.is_none() { self.imdb.clone_from(&other.imdb); }
        true
    }
}

fn compatible<T: PartialEq>(a: Option<T>, b: Option<T>) -> bool {
    match (a, b) {
        (Some(x), Some(y)) => x == y,
        _ => true,
    }
}

/// 「资源」卡上的进度：直接问播放源要「看到第几秒 / 片长」。
///
/// 列表接口（飞牛的搜索 / 列表）对短剧、没刮削的条目给的片长是 0，
/// 用列表算出来的进度恒为 0；播放源那边的片长才可靠。片长仍为 0
/// （真的不知道）时返回 `None`，让调用方回落到列表里的值。
fn live_progress(source: &dyn MediaSource, raw_id: &str) -> Option<f64> {
    let play = source.play_source(raw_id).ok()?;
    if play.duration_seconds == 0 {
        return None;
    }
    Some(
        (play.position_seconds as f64 / play.duration_seconds as f64).clamp(0.0, 1.0),
    )
}

/// 没有明确父级的单集不能凭剧名提升或合并。
fn promote_episode(item: &mut MediaItem) {
    if !matches!(item.kind, MediaKind::Episode | MediaKind::Season) {
        return;
    }
    let Some(parent) = item.parent_id.clone() else {
        return;
    };

    item.id = parent;
    if let Some(title) = item.parent_title.take().filter(|t| !t.trim().is_empty()) {
        item.title = title;
    }
    item.kind = MediaKind::Series;
    item.season_number = None;
    item.episode_number = None;
    item.parent_id = None;
}

/// 同一个源给了多条时留哪条：有进度 > 条目层级更靠上（剧 > 季 > 集）>
/// 分辨率更高。都打平就保留先到的那条（服务器返回的顺序）。
fn preferred(candidate: &Candidate, existing: &Candidate) -> bool {
    let candidate_watched = candidate.item.progress > 0.0;
    let existing_watched = existing.item.progress > 0.0;
    if candidate_watched != existing_watched {
        return candidate_watched;
    }

    let candidate_kind = kind_rank(candidate.item.kind);
    let existing_kind = kind_rank(existing.item.kind);
    if candidate_kind != existing_kind {
        return candidate_kind > existing_kind;
    }

    resolution_rank(&candidate.item.resolution) > resolution_rank(&existing.item.resolution)
}

/// 条目层级：剧 / 电影 > 季 > 集 / 视频。同一个源同时给剧和它的季时留剧。
fn kind_rank(kind: MediaKind) -> u8 {
    match kind {
        MediaKind::Series | MediaKind::Movie | MediaKind::Collection => 3,
        MediaKind::Season => 2,
        MediaKind::Episode | MediaKind::Video | MediaKind::Channel | MediaKind::Programme => 1,
        _ => 0,
    }
}

/// 分辨率粗排：4K > 1440p > 1080p > 720p。
fn resolution_rank(resolution: &Option<String>) -> u8 {
    let Some(text) = resolution else {
        return 0;
    };
    let lower = text.to_lowercase();
    if lower.contains("4320") || lower.contains("8k") {
        5
    } else if lower.contains("2160") || lower.contains("4k") {
        4
    } else if lower.contains("1440") {
        3
    } else if lower.contains("1080") {
        2
    } else if lower.contains("720") {
        1
    } else {
        0
    }
}

/// 同一部片的所有来源，第一条是主条目。
struct Group {
    key: GroupKey,
    candidates: Vec<Candidate>,
}

impl Group {
    fn new(key: GroupKey, candidate: Candidate) -> Self {
        Self {
            key,
            candidates: vec![candidate],
        }
    }

    fn push(&mut self, candidate: Candidate) {
        if let Some(existing) = self
            .candidates
            .iter_mut()
            .find(|existing| existing.item.id == candidate.item.id)
        {
            if preferred(&candidate, existing) {
                *existing = candidate;
            }
            return;
        }

        self.candidates.push(candidate);
    }

    fn sort(&mut self) {
        self.candidates.sort_by(|a, b| {
            let a_watched = a.item.progress > 0.0;
            let b_watched = b.item.progress > 0.0;
            b_watched
                .cmp(&a_watched)
                .then(a.priority.cmp(&b.priority))
                .then(
                    resolution_rank(&b.item.resolution)
                        .cmp(&resolution_rank(&a.item.resolution)),
                )
        });
    }

    fn has_progress(&self) -> bool {
        self.candidates.iter().any(|c| c.item.progress > 0.0)
    }

    fn finish(mut self) -> MediaItem {
        let primary = self.candidates.remove(0);
        let sources = std::iter::once(&primary)
            .chain(self.candidates.iter())
            .map(|candidate| ItemSource {
                available: true,
                label: None,
                item_id: candidate.item.id.clone(),
                source_id: candidate.source_id.clone(),
                source_name: candidate.source_name.clone(),
                resolution: candidate.item.resolution.clone(),
                progress: candidate.item.progress,
            })
            .collect();

        let mut item = primary.item;
        item.sources = sources;
        item
    }
}

/// 能直接起播的类型。目录和未知类型不能：目录只进浏览，点播放没有意义。
fn is_playable_kind(kind: MediaKind) -> bool {
    matches!(
        kind,
        MediaKind::Movie
            | MediaKind::Series
            | MediaKind::Episode
            | MediaKind::Video
            | MediaKind::Channel
    )
}

fn no_playable_err() -> MediaError {
    MediaError::Other("这个库里还没有能直接播放的条目".into())
}

/// 从池里均匀随机取一条。种子取时间纳秒混进程 id：随机播放不需要密码学强度。
fn pick_random(pool: &[MediaItem]) -> Option<MediaItem> {
    if pool.is_empty() {
        return None;
    }
    let mut seed = shuffle_seed();
    let idx = (xorshift64(&mut seed) % pool.len() as u64) as usize;
    pool.get(idx).cloned()
}

fn shuffle_seed() -> u64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    let mut seed = nanos ^ (std::process::id() as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    xorshift64(&mut seed) | 1
}

fn xorshift64(x: &mut u64) -> u64 {
    *x ^= *x << 13;
    *x ^= *x >> 7;
    *x ^= *x << 17;
    *x
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shuffle_pool_skips_folders_and_unknown() {
        assert!(is_playable_kind(MediaKind::Movie));
        assert!(is_playable_kind(MediaKind::Series));
        assert!(is_playable_kind(MediaKind::Episode));
        assert!(is_playable_kind(MediaKind::Video));
        assert!(is_playable_kind(MediaKind::Channel));
        assert!(!is_playable_kind(MediaKind::Collection));
        assert!(!is_playable_kind(MediaKind::Programme));
        assert!(!is_playable_kind(MediaKind::Folder));
        assert!(!is_playable_kind(MediaKind::Unknown));
        assert!(!is_playable_kind(MediaKind::Season));
    }

    #[test]
    fn pick_random_returns_a_member_and_none_for_empty() {
        let pool: Vec<MediaItem> = (0..8)
            .map(|i| hit("a", &format!("m{i}"), "T", MediaKind::Movie, None, 0.0))
            .collect();
        for _ in 0..32 {
            let picked = pick_random(&pool).expect("非空池必须能挑出一条");
            assert!(pool.iter().any(|m| m.id == picked.id));
        }
        assert!(pick_random(&[]).is_none());
    }

    /// 随机播放的假源：按页生成条目（每 5 条一个目录），total 驱动 has_more；
    /// `folder_pages` 里的页整页都是目录，用来测随机页抽空后的兜底。
    struct ShuffleStub {
        total: i64,
        folder_pages: Vec<i32>,
        pages: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    }

    impl ShuffleStub {
        fn gen(&self, page: i32, page_size: i32) -> Paged<MediaItem> {
            let start = ((page - 1) * page_size) as i64;
            let count = (self.total - start).max(0).min(page_size as i64) as usize;
            let all_folders = self.folder_pages.contains(&page);
            let items = (0..count)
                .map(|i| {
                    let n = start + i as i64;
                    let kind = if all_folders || n % 5 == 4 {
                        crate::models::MediaKind::Folder
                    } else {
                        crate::models::MediaKind::Movie
                    };
                    hit("s", &n.to_string(), "T", kind, None, 0.0)
                })
                .collect();
            Paged { items, total: self.total, page, page_size, has_more: None, next_cursor: None, meta: None }
        }
    }

    impl MediaSource for ShuffleStub {
        fn kind(&self) -> &'static str {
            "local"
        }
        fn name(&self) -> &str {
            "shuffle-stub"
        }
        fn login(&mut self) -> Result<()> {
            Ok(())
        }
        fn libraries(&self) -> Result<Vec<MediaLibrary>> {
            Ok(vec![MediaLibrary {
                id: "lib".into(),
                title: "影视".into(),
                source_id: "s".into(),
                poster_path: None,
                item_count: None,
                category: "Movie".into(),
            }])
        }
        fn items(
            &self,
            _library_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            self.pages.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            Ok(self.gen(page, page_size))
        }
        fn children(
            &self,
            _parent_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }
        fn search(&self, _query: &str) -> Result<Vec<MediaItem>> {
            Ok(Vec::new())
        }
        fn detail(&self, _item_id: &str) -> Result<MediaDetail> {
            Err(MediaError::Other("stub".into()))
        }
        fn records(&self) -> Result<Vec<PlayRecord>> {
            Ok(Vec::new())
        }
        fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> {
            Ok(())
        }
        fn play_source(&self, _item_id: &str) -> Result<PlaySource> {
            Err(MediaError::Other("stub".into()))
        }
        fn image_source(&self, _path: &str) -> Result<ImageSource> {
            Err(MediaError::Other("stub".into()))
        }
    }

    #[test]
    fn shuffle_pick_probe_pages_and_skips_folders() {
        // PAGE_SIZE=100、total=250：第 1 页探到还有更多，再随机抽一页。
        // 单次挑选最多 2 次请求（抽中第 1 页则复用，不再发请求）。
        let pages = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut hub = MediaHub::new();
        hub.add_source(
            "s",
            Box::new(ShuffleStub { total: 250, folder_pages: Vec::new(), pages: pages.clone() }),
        )
        .unwrap();

        for _ in 0..50 {
            let picked = hub.shuffle_pick("s:lib").unwrap();
            let n: i64 = picked.id.trim_start_matches("s:").parse().unwrap();
            assert!(n < 250, "只能挑库内条目，挑到 {n}");
            assert_ne!(n % 5, 4, "目录不能进随机池");
        }
        let used = pages.load(std::sync::atomic::Ordering::SeqCst);
        assert!(used <= 100, "每次挑选最多 2 次请求，50 次用了 {used} 次");
    }

    #[test]
    fn shuffle_pick_falls_back_when_probed_pages_are_folders() {
        // 第 2、3 页整页目录：随机抽到它们要能重试，最终兜底第 1 页。
        let mut hub = MediaHub::new();
        hub.add_source(
            "s",
            Box::new(ShuffleStub {
                total: 250,
                folder_pages: vec![2, 3],
                pages: Default::default(),
            }),
        )
        .unwrap();
        for _ in 0..20 {
            let picked = hub.shuffle_pick("s:lib").unwrap();
            let n: i64 = picked.id.trim_start_matches("s:").parse().unwrap();
            assert!(n < 100, "目录页抽空后应兜底第 1 页，挑到 {n}");
        }
    }

    #[test]
    fn shuffle_pick_errors_on_library_without_playable_items() {
        let mut hub = MediaHub::new();
        hub.add_source(
            "s",
            Box::new(ShuffleStub { total: 0, folder_pages: Vec::new(), pages: Default::default() }),
        )
        .unwrap();
        let err = hub.shuffle_pick("s:lib").unwrap_err();
        assert!(err.to_string().contains("能直接播放"), "{err}");
    }

    /// 收藏并发测试的假源：`favorites` 里先记一次「同时在 favorites 里的源数」
    /// 峰值（`inflight` / `peak`），停留一会儿再出来。串行实现峰值永远是 1；
    /// 并发实现两个源在停留窗口内重叠，峰值 >= 2。`fail` 的源直接报错。
    struct FavStub {
        tag: &'static str,
        items: Vec<MediaItem>,
        total: i64,
        fail: bool,
        inflight: std::sync::Arc<std::sync::atomic::AtomicUsize>,
        peak: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    }

    impl MediaSource for FavStub {
        fn kind(&self) -> &'static str {
            "local"
        }
        fn name(&self) -> &str {
            self.tag
        }
        fn login(&mut self) -> Result<()> {
            Ok(())
        }
        fn libraries(&self) -> Result<Vec<MediaLibrary>> {
            Ok(Vec::new())
        }
        fn items(
            &self,
            _library_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }
        fn children(
            &self,
            _parent_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }
        fn search(&self, _query: &str) -> Result<Vec<MediaItem>> {
            Ok(Vec::new())
        }
        fn detail(&self, _item_id: &str) -> Result<MediaDetail> {
            Err(MediaError::Other("stub".into()))
        }
        fn records(&self) -> Result<Vec<PlayRecord>> {
            Ok(Vec::new())
        }
        fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> {
            Ok(())
        }
        fn play_source(&self, _item_id: &str) -> Result<PlaySource> {
            Err(MediaError::Other("stub".into()))
        }
        fn image_source(&self, _path: &str) -> Result<ImageSource> {
            Err(MediaError::Other("stub".into()))
        }

        fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
            if self.fail {
                return Err(MediaError::Other(format!("{}: 收藏拉取失败", self.tag)));
            }
            // 记并发峰值；停留 100ms 给另一个源留出重叠窗口。
            let now = self.inflight.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
            self.peak.fetch_max(now, std::sync::atomic::Ordering::SeqCst);
            std::thread::sleep(std::time::Duration::from_millis(100));
            self.inflight.fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
            Ok(Paged { items: self.items.clone(), total: self.total, page, page_size, has_more: None, next_cursor: None, meta: None })
        }
    }

    #[test]
    fn favorites_queries_sources_concurrently_in_order() {
        let inflight = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let peak = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut hub = MediaHub::new();
        hub.add_source(
            "s1",
            Box::new(FavStub {
                tag: "s1",
                items: vec![hit("s1", "f1", "收藏一", MediaKind::Movie, None, 0.0)],
                total: 1,
                fail: false,
                inflight: inflight.clone(),
                peak: peak.clone(),
            }),
        )
        .unwrap();
        hub.add_source(
            "s2",
            Box::new(FavStub {
                tag: "s2",
                items: vec![
                    hit("s2", "f2", "收藏二", MediaKind::Movie, None, 0.0),
                    hit("s2", "f3", "收藏三", MediaKind::Movie, None, 0.0),
                ],
                total: 2,
                fail: false,
                inflight,
                peak: peak.clone(),
            }),
        )
        .unwrap();

        let paged = hub.favorites(1, 50).expect("两个源都成功，收藏应能拿到");
        assert_eq!(paged.total, 3);
        // 输出按源顺序排列，条目 id 带源前缀（与 records() 同口径）。
        let ids: Vec<&str> = paged.items.iter().map(|m| m.id.as_str()).collect();
        assert_eq!(ids, vec!["s1:f1", "s2:f2", "s2:f3"]);
        // 并发钉死：串行实现（旧行为）下两个源一前一后，峰值永远是 1。
        assert!(peak.load(std::sync::atomic::Ordering::SeqCst) >= 2,
                "favorites 应逐源并发查询（峰值 >= 2）");
    }

    #[test]
    fn favorites_errors_only_when_all_sources_fail() {
        let new_counters = || {
            (std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0)),
             std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0)))
        };

        let (inflight1, peak1) = new_counters();
        let mut all_fail = MediaHub::new();
        all_fail.add_source(
            "s1",
            Box::new(FavStub { tag: "s1", items: vec![], total: 0, fail: true,
                               inflight: inflight1.clone(), peak: peak1.clone() }),
        ).unwrap();
        all_fail.add_source(
            "s2",
            Box::new(FavStub { tag: "s2", items: vec![], total: 0, fail: true,
                               inflight: inflight1, peak: peak1 }),
        ).unwrap();
        assert!(all_fail.favorites(1, 50).is_err(), "全部源失败才报错");

        // 一个成功一个失败：跳过失败的，返回成功那份。
        let (inflight2, peak2) = new_counters();
        let mut mixed = MediaHub::new();
        mixed.add_source(
            "s1",
            Box::new(FavStub { tag: "s1", items: vec![], total: 0, fail: true,
                               inflight: inflight2.clone(), peak: peak2.clone() }),
        ).unwrap();
        mixed.add_source(
            "s2",
            Box::new(FavStub {
                tag: "s2",
                items: vec![hit("s2", "f9", "收藏", MediaKind::Movie, None, 0.0)],
                total: 1,
                fail: false,
                inflight: inflight2,
                peak: peak2,
            }),
        ).unwrap();
        let paged = mixed.favorites(1, 50).expect("一个源成功就应有收藏");
        assert_eq!(paged.items.len(), 1);
        assert_eq!(paged.total, 1);
    }

    fn key(title: &str, year: Option<i32>, episodes: Option<i32>) -> GroupKey {
        GroupKey {
            id: title.to_owned() + &format!("{year:?}{episodes:?}"),
            tmdb: Some(77),
            imdb: None,
            year,
            kind: MediaKind::Series,
            episodes,
        }
    }

    #[test]
    fn absorb_does_not_pollute_group_on_failed_match() {
        // 组里已有「10 集」，候选是另一个年份、12 集：不该合并。
        let mut group = key("running man", None, Some(10));
        let candidate = key("running man", Some(2023), Some(12));
        assert!(!group.absorb(&candidate));

        // 上次失败不能把 2023 留在组键上：同一年、10 集的条目仍应合并。
        let later = key("running man", Some(2023), Some(10));
        assert!(group.absorb(&later));
        assert_eq!(group.year, Some(2023));
        assert_eq!(group.episodes, Some(10));
    }

    #[test]
    fn absorb_keeps_conflicting_year_apart() {
        let mut group = key("same name", Some(2023), None);
        assert!(!group.absorb(&key("same name", Some(2024), None)));
        assert_eq!(group.year, Some(2023));
    }

    /// 重复交同一个源（加第二个源后整批重连、失败后重试）不能在图里留下两份，
    /// 否则 `libraries()` 会出重复 id，界面列表的 key 直接撞车。
    #[test]
    fn repeated_push_replaces_instead_of_duplicating() {
        struct Stub;
        impl MediaSource for Stub {
            fn kind(&self) -> &'static str {
                "local"
            }
            fn name(&self) -> &str {
                "stub"
            }
            fn login(&mut self) -> Result<()> {
                Ok(())
            }
            fn libraries(&self) -> Result<Vec<MediaLibrary>> {
                Ok(Vec::new())
            }
            fn items(
                &self,
                _library_id: &str,
                page: i32,
                page_size: i32,
                _query: &ListQuery,
            ) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn children(
                &self,
                _parent_id: &str,
                page: i32,
                page_size: i32,
                _query: &ListQuery,
            ) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn search(&self, _query: &str) -> Result<Vec<MediaItem>> {
                Ok(Vec::new())
            }
            fn detail(&self, _item_id: &str) -> Result<MediaDetail> {
                Err(MediaError::Other("stub".into()))
            }
            fn records(&self) -> Result<Vec<PlayRecord>> {
                Ok(Vec::new())
            }
            fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> {
                Ok(())
            }
            fn play_source(&self, _item_id: &str) -> Result<PlaySource> {
                Err(MediaError::Other("stub".into()))
            }
            fn image_source(&self, _path: &str) -> Result<ImageSource> {
                Err(MediaError::Other("stub".into()))
            }
        }

        let mut hub = MediaHub::new();
        hub.push_source("local-1", Box::new(Stub));
        hub.push_source("local-1", Box::new(Stub));
        hub.push_source("fnos-1", Box::new(Stub));
        assert_eq!(hub.sources().len(), 2);
        assert_eq!(hub.sources().iter().filter(|s| s.id == "local-1").count(), 1);
    }

    #[test]
    fn custom_home_qualifies_ids_and_missing_capability_is_an_error() {
        struct HomeStub(bool);
        impl MediaSource for HomeStub {
            fn kind(&self) -> &'static str { "custom" }
            fn name(&self) -> &str { "stub" }
            fn login(&mut self) -> Result<()> { Ok(()) }
            fn libraries(&self) -> Result<Vec<MediaLibrary>> { Ok(Vec::new()) }
            fn items(&self, _library_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn children(&self, _parent_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn search(&self, _query: &str) -> Result<Vec<MediaItem>> { Ok(Vec::new()) }
            fn detail(&self, _item_id: &str) -> Result<MediaDetail> { Err(MediaError::Other("stub".into())) }
            fn records(&self) -> Result<Vec<PlayRecord>> { Ok(Vec::new()) }
            fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> { Ok(()) }
            fn play_source(&self, _item_id: &str) -> Result<PlaySource> { Err(MediaError::Other("stub".into())) }
            fn image_source(&self, _path: &str) -> Result<ImageSource> { Err(MediaError::Other("stub".into())) }
            fn home_feed(&self) -> Result<Option<crate::models::HomeFeed>> {
                if !self.0 {
                    return Ok(None);
                }
                Ok(Some(crate::models::HomeFeed {
                    sections: vec![crate::models::HomeSection {
                        id: "row".into(),
                        title: "推荐".into(),
                        kind: String::new(),
                        more_id: Some("more".into()),
                        more_target: Some("list".into()),
                        item_count: Some(10),
                        items: vec![MediaItem {
                            id: "m1".into(),
                            title: "影片".into(),
                            parent_id: Some("p1".into()),
                            group_key: Some("series".into()),
                            ..MediaItem::default()
                        }],
                    }],
                }))
            }
            fn filter_definitions(&self) -> Result<Option<Vec<crate::models::FilterDefinition>>> {
                if !self.0 {
                    return Ok(None);
                }
                Ok(Some(vec![crate::models::FilterDefinition {
                    key: "genre".into(),
                    label: "题材".into(),
                    kind: "select".into(),
                    options: vec![crate::models::FilterOption {
                        value: "drama".into(),
                        label: "剧情".into(),
                    }],
                    depends_on: None,
                }]))
            }
            fn filter_definitions_scoped(
                &self,
                scope_id: Option<&str>,
                query: &ListQuery,
            ) -> Result<Option<Vec<crate::models::FilterDefinition>>> {
                if !self.0 {
                    return Ok(None);
                }
                if scope_id.is_none() {
                    return self.filter_definitions();
                }
                assert_eq!(scope_id, Some("row"));
                assert_eq!(
                    query.filters.get("genre").and_then(|value| value.as_str()),
                    Some("drama")
                );
                Ok(Some(vec![crate::models::FilterDefinition {
                    key: "scoped".into(),
                    label: "范围筛选".into(),
                    kind: "select".into(),
                    options: vec![],
                    depends_on: None,
                }]))
            }
        }

        let mut hub = MediaHub::new();
        hub.push_source("custom-1", Box::new(HomeStub(true)));
        hub.push_source("plain-1", Box::new(HomeStub(false)));

        let feed = hub.custom_home("custom-1").unwrap();
        let section = &feed.sections[0];
        assert_eq!(section.id, qualify("custom-1", "row"));
        assert_eq!(section.more_id.as_deref(), Some(qualify("custom-1", "more").as_str()));
        assert_eq!(section.more_target.as_deref(), Some("list"));
        assert_eq!(section.item_count, Some(10));
        let item = &section.items[0];
        assert_eq!(item.id, qualify("custom-1", "m1"));
        assert_eq!(item.group_key.as_deref(), Some("series"));
        assert_eq!(item.source_id, "custom-1");
        assert_eq!(item.parent_id.as_deref(), Some(qualify("custom-1", "p1").as_str()));

        let filters = hub.custom_filters("custom-1").unwrap();
        assert_eq!(filters[0].key, "genre");
        assert_eq!(filters[0].options[0].value, "drama");

        let mut query = ListQuery::default();
        query.filters.insert("genre".into(), serde_json::json!("drama"));
        let scope = qualify("custom-1", "row");
        let scoped = hub.custom_filters_scoped("custom-1", Some(&scope), &query).unwrap();
        assert_eq!(scoped[0].key, "scoped");
        let other_scope = qualify("plain-1", "row");
        assert!(hub.custom_filters_scoped("custom-1", Some(&other_scope), &query).is_err());
        let unscoped = hub.custom_filters_scoped("custom-1", Some(""), &query).unwrap();
        assert_eq!(unscoped[0].key, "genre");

        match hub.custom_home("plain-1") {
            Err(MediaError::Custom { code, .. }) => assert_eq!(code, "UNSUPPORTED"),
            other => panic!("缺少首页能力必须回 UNSUPPORTED，实际 {other:?}"),
        }
        match hub.custom_filters("plain-1") {
            Err(MediaError::Custom { code, .. }) => assert_eq!(code, "UNSUPPORTED"),
            other => panic!("缺少筛选能力必须回 UNSUPPORTED，实际 {other:?}"),
        }
        assert!(hub.custom_home("missing").is_err());
    }

    #[test]
    fn content_identity_prefers_tmdb_and_falls_back_to_source_item() {
        struct IdentityStub;
        impl MediaSource for IdentityStub {
            fn kind(&self) -> &'static str { "local" }
            fn name(&self) -> &str { "stub" }
            fn login(&mut self) -> Result<()> { Ok(()) }
            fn libraries(&self) -> Result<Vec<MediaLibrary>> { Ok(Vec::new()) }
            fn items(&self, _library_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn children(&self, _parent_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn search(&self, _query: &str) -> Result<Vec<MediaItem>> { Ok(Vec::new()) }
            fn detail(&self, item_id: &str) -> Result<MediaDetail> {
                if item_id == "ep" {
                    return Ok(MediaDetail {
                        id: item_id.to_owned(),
                        title: "第 1 集".to_owned(),
                        kind: MediaKind::Episode,
                        season_number: Some(1),
                        episode_number: Some(2),
                        original_title: None,
                        overview: None,
                        poster_path: None,
                        backdrop_path: None,
                        logo_path: None,
                        rating: None,
                        release_date: None,
                        runtime_seconds: None,
                        season_count: None,
                        local_season_count: None,
                        episode_count: None,
                        local_episode_count: None,
                        status: None,
                        resolution: None,
                        audio_type: None,
                        color_range: None,
                        next_item_id: None,
                        play_item_id: Some(item_id.to_owned()),
                        single_child_id: None,
                        parent_id: None,
                        is_favorite: None,
                        is_watched: None,
                        tmdb_id: Some("1396".to_owned()),
                        imdb_id: None,
                        genres: Vec::new(),
                        series_id: None,
                        series_name: None,
                        season_name: None,
                    });
                }
                Err(MediaError::Other("stub".into()))
            }
            fn records(&self) -> Result<Vec<PlayRecord>> { Ok(Vec::new()) }
            fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> { Ok(()) }
            fn play_source(&self, _item_id: &str) -> Result<PlaySource> { Err(MediaError::Other("stub".into())) }
            fn image_source(&self, _path: &str) -> Result<ImageSource> { Err(MediaError::Other("stub".into())) }
        }
        let mut hub = MediaHub::new();
        hub.push_source("local-1", Box::new(IdentityStub));
        let episode = hub.content_identity("local-1:ep");
        assert_eq!(episode.content_key, "tmdb:tv:1396:s1:e2");
        assert_eq!(episode.season, 1);
        assert_eq!(episode.episode, 2);
        let fallback = hub.content_identity("local-1:missing");
        assert_eq!(fallback.content_key, "src:local-1:missing");
        assert_eq!(hub.source_kind("local-1"), Some("local"));
        assert!(local_progress_kind("local"));
        assert!(!local_progress_kind("emby"));
    }

    #[test]
    fn qualify_and_split_roundtrip() {
        assert_eq!(qualify("fnos-1", "abc"), "fnos-1:abc");
        assert_eq!(split("fnos-1:abc").unwrap(), ("fnos-1", "abc"));
        // 图片路径带前导斜杠也照样切第一个冒号。
        assert_eq!(
            split("fnos-1:/4e/05/poster.webp").unwrap(),
            ("fnos-1", "/4e/05/poster.webp")
        );
        assert!(split("abc").is_err());
        assert!(split(":abc").is_err());
        assert!(split("fnos-1:").is_err());
        assert_eq!(qualify("fnos-1", ""), "");
    }


    // —— 用一个假源验证「进出带前缀」这件事，不碰网络 ——

    struct Mock {
        tag: &'static str,
        hits: Vec<MediaItem>,
        fail_search: bool,
        /// 详情页的「已看完」标记。飞牛标已看后会把续播点 ts 清零，
        /// 用来测「资源」行按 is_watched 显示、而不是被清零的 ts 骗成未看。
        is_watched: Option<bool>,
        /// 播放源回报的续播点（秒）。飞牛标已看后会清零。
        play_position: u64,
        /// `set_watched` 写回后的已看态：真源标记后服务端状态就翻了，
        /// 重读 detail 要跟着变（写读同口径链路靠它钉住）。
        marked_watched: std::sync::atomic::AtomicBool,
        /// 缓存用例要数「到底问了几次服务器」。
        detail_calls: std::sync::Arc<std::sync::atomic::AtomicUsize>,
        search_calls: std::sync::Arc<std::sync::atomic::AtomicUsize>,
        info_calls: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    }

    impl Mock {
        fn boxed(tag: &'static str) -> Box<dyn MediaSource> {
            Box::new(Self {
                tag,
                hits: Vec::new(),
                fail_search: false,
                is_watched: None,
                play_position: 30,
                marked_watched: Default::default(),
                detail_calls: Default::default(),
                search_calls: Default::default(),
                info_calls: Default::default(),
            })
        }

        fn with_hits(tag: &'static str, hits: Vec<MediaItem>) -> Box<dyn MediaSource> {
            Box::new(Self {
                tag,
                hits,
                fail_search: false,
                is_watched: None,
                play_position: 30,
                marked_watched: Default::default(),
                detail_calls: Default::default(),
                search_calls: Default::default(),
                info_calls: Default::default(),
            })
        }

        /// 飞牛「标已看后 ts 清零」场景：detail 报 is_watched=true，播放源续播点为 0。
        fn watched(tag: &'static str, hits: Vec<MediaItem>) -> Box<dyn MediaSource> {
            Box::new(Self {
                tag,
                hits,
                fail_search: false,
                is_watched: Some(true),
                play_position: 0,
                marked_watched: Default::default(),
                detail_calls: Default::default(),
                search_calls: Default::default(),
                info_calls: Default::default(),
            })
        }

        fn failing(tag: &'static str) -> Box<dyn MediaSource> {
            Box::new(Self {
                tag,
                hits: Vec::new(),
                fail_search: true,
                is_watched: None,
                play_position: 30,
                marked_watched: Default::default(),
                detail_calls: Default::default(),
                search_calls: Default::default(),
                info_calls: Default::default(),
            })
        }
    }

    /// 带调用计数的 Mock：返回句柄、`detail` 次数、`search` 次数。
    fn counting(
        tag: &'static str,
        hits: Vec<MediaItem>,
        fail_search: bool,
    ) -> (
        Box<dyn MediaSource>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
    ) {
        let (source, detail_calls, search_calls, _) = counting_all_with_fail(tag, hits, fail_search);
        (source, detail_calls, search_calls)
    }

    fn counting_all(
        tag: &'static str,
        hits: Vec<MediaItem>,
    ) -> (
        Box<dyn MediaSource>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
    ) {
        counting_all_with_fail(tag, hits, false)
    }

    fn counting_all_with_fail(
        tag: &'static str,
        hits: Vec<MediaItem>,
        fail_search: bool,
    ) -> (
        Box<dyn MediaSource>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
        std::sync::Arc<std::sync::atomic::AtomicUsize>,
    ) {
        let detail_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let search_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let info_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mock = Mock {
            tag,
            hits,
            fail_search,
            is_watched: None,
            play_position: 30,
            marked_watched: Default::default(),
            detail_calls: detail_calls.clone(),
            search_calls: search_calls.clone(),
            info_calls: info_calls.clone(),
        };
        (Box::new(mock), detail_calls, search_calls, info_calls)
    }

    impl MediaSource for Mock {
        fn kind(&self) -> &'static str {
            "fnos"
        }

        fn name(&self) -> &str {
            self.tag
        }

        fn login(&mut self) -> Result<()> {
            Ok(())
        }

        fn libraries(&self) -> Result<Vec<MediaLibrary>> {
            Ok(vec![MediaLibrary {
                id: format!("lib-{}", self.tag),
                title: "影视".to_string(),
                source_id: self.tag.to_string(),
                poster_path: Some("/p.webp".into()),
                item_count: None,
                category: "Movie".into(),
            }])
        }

        fn items(
            &self,
            library_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged {
                items: vec![self.item("1", library_id)],
                total: 1,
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
            Ok(Paged {
                items: vec![self.item("2", parent_id)],
                total: 1,
                page,
                page_size,
                has_more: None, next_cursor: None, meta: None,
            })
        }

        fn search(&self, _query: &str) -> Result<Vec<MediaItem>> {
            self.search_calls
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            if self.fail_search {
                return Err(MediaError::Other("搜索接口 500".into()));
            }
            Ok(self.hits.clone())
        }

        fn detail(&self, item_id: &str) -> Result<MediaDetail> {
            self.detail_calls
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            // 有 hit 时按 hit 的字段回，方便测「详情 → 资源列表」这条链路。
            let hit = self.hits.iter().find(|hit| hit.id == item_id);
            Ok(MediaDetail {
                id: item_id.to_string(),
                title: hit
                    .map(|hit| hit.title.clone())
                    .unwrap_or_else(|| format!("{}-{item_id}", self.tag)),
                kind: hit
                    .map(|hit| hit.kind)
                    .unwrap_or(crate::models::MediaKind::Series),
                season_number: None,
                episode_number: None,
                episode_count: hit.and_then(|hit| hit.episode_count),
                local_episode_count: hit.and_then(|hit| hit.local_episode_count),
                resolution: hit.and_then(|hit| hit.resolution.clone()),
                original_title: None,
                overview: None,
                poster_path: Some("/p.webp".into()),
                backdrop_path: Some("/b.webp".into()),
                logo_path: None,
                rating: None,
                release_date: hit.and_then(|h| h.year.map(|y| format!("{y}-01-01"))),
                runtime_seconds: None,
                season_count: None,
                local_season_count: None,
                status: None,
                audio_type: None,
                color_range: None,
                next_item_id: Some("4".into()),
                play_item_id: Some("3".into()),
                single_child_id: None,
                parent_id: None,
                is_favorite: None,
                is_watched: if self
                    .marked_watched
                    .load(std::sync::atomic::Ordering::SeqCst)
                {
                    Some(true)
                } else {
                    self.is_watched
                },
                tmdb_id: hit.and_then(|h| h.tmdb_id.clone()),
                imdb_id: hit.and_then(|h| h.imdb_id.clone()),
                genres: Vec::new(),
                series_id: Some("1".into()),
                series_name: None,
                season_name: None,
            })
        }

        fn media_info(&self, _item_id: &str) -> Result<crate::models::MediaInfo> {
            self.info_calls
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            Ok(crate::models::MediaInfo::default())
        }

        fn records(&self) -> Result<Vec<PlayRecord>> {
            // 两个源给出不同的最近播放时间，合并后应倒序。
            let last = if self.tag == "a" { 100 } else { 200 };
            Ok(vec![PlayRecord {
                item_id: "9".into(),
                title: format!("{}-9", self.tag),
                source_id: self.tag.to_string(),
                series_title: None,
                parent_id: None,
                series_id: Some("9".into()),
                season_number: None,
                episode_number: None,
                poster_path: Some("/p.webp".into()),
                backdrop_path: Some("/b.webp".into()),
                position_seconds: 10,
                duration_seconds: 100,
                last_played: Some(last),
            }])
        }

        fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> {
            Ok(())
        }

        fn set_watched(&self, _item_id: &str, watched: bool) -> Result<()> {
            self.marked_watched
                .store(watched, std::sync::atomic::Ordering::SeqCst);
            Ok(())
        }

        fn play_source(&self, item_id: &str) -> Result<PlaySource> {
            Ok(PlaySource {
                item_id: item_id.to_string(),
                title: String::new(),
                url: format!("http://{}/{item_id}", self.tag),
                headers: Vec::new(),
                is_direct: true,
                disc: false,
                media_guid: String::new(),
                video_guid: None,
                audio_guid: None,
                subtitle_guid: None,
                // 非零进度：单源「资源」行的「看过 X%」由它现算。
                // 飞牛标已看后会清零（play_position=0），资源行要改按 is_watched 显示。
                position_seconds: self.play_position,
                duration_seconds: 100,
                overview: None,
                poster_path: Some("/p.webp".into()),
                resolution: None,
                color_range: None,
                dolby_vision: false,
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

        fn image_source(&self, path: &str) -> Result<ImageSource> {
            Ok(ImageSource {
                url: format!("http://{}{path}", self.tag),
                headers: Vec::new(),
                proxy: String::new(),
                object_id: None,
            })
        }
    }

    impl Mock {
        fn item(&self, id: &str, parent: &str) -> MediaItem {
            MediaItem {
                id: id.to_string(),
                title: format!("{}-{id}", self.tag),
                kind: crate::models::MediaKind::Video,
                tmdb_id: None,
                imdb_id: None,
                source_id: self.tag.to_string(),
                poster_path: Some("/x.webp".into()),
                parent_id: Some(parent.to_string()),
                parent_title: None,
                year: None,
                runtime_seconds: None,
                progress: 0.0,
                is_favorite: false,
                is_watched: None,
                overview: None,
                resolution: None,
                last_played: None,
                season_number: None,
                episode_number: None,
                episode_count: None,
                local_episode_count: None,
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
    }

    fn hit(
        tag: &str,
        id: &str,
        title: &str,
        kind: crate::models::MediaKind,
        year: Option<i32>,
        progress: f64,
    ) -> MediaItem {
        MediaItem {
            id: id.to_string(),
            title: title.to_string(),
            kind,
            source_id: tag.to_string(),
            tmdb_id: Some("157336".into()),
            imdb_id: None,
            poster_path: None,
            parent_id: None,
            parent_title: None,
            year,
            runtime_seconds: None,
            progress,
            is_favorite: false,
            is_watched: None,
            overview: None,
            resolution: Some("1080p".into()),
            last_played: None,
            season_number: None,
            episode_number: None,
            episode_count: None,
            local_episode_count: None,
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

    fn hub_with(
        a: Vec<MediaItem>,
        b: Vec<MediaItem>,
    ) -> MediaHub {
        let mut hub = MediaHub::new();
        hub.add_source("a", Mock::with_hits("a", a)).unwrap();
        hub.add_source("b", Mock::with_hits("b", b)).unwrap();
        hub
    }

    #[test]
    fn search_merges_the_same_movie_across_sources() {
        let hub = hub_with(
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            vec![hit("b", "2", "some.movie.2023.2160p", crate::models::MediaKind::Movie, Some(2023), 0.0)],
        );

        let result = hub.search("some").unwrap();
        assert_eq!(result.items.len(), 1);
        let item = &result.items[0];
        // 源顺序在前的是主条目。
        assert_eq!(item.id, "a:1");
        assert_eq!(item.sources.len(), 2);
        assert_eq!(item.sources[0].item_id, "a:1");
        assert_eq!(item.sources[1].item_id, "b:2");
        assert_eq!(item.sources[1].source_name, "b");
    }

    #[test]
    fn search_prefers_the_source_with_progress() {
        let hub = hub_with(
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            vec![hit("b", "2", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.5)],
        );

        let result = hub.search("some").unwrap();
        assert_eq!(result.items[0].id, "b:2");
        assert_eq!(result.items[0].sources[0].source_id, "b");
        assert_eq!(result.items[0].sources[1].source_id, "a");
    }

    #[test]
    fn search_keeps_different_years_apart() {
        let hub = hub_with(
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            vec![hit("b", "2", "Some Movie", crate::models::MediaKind::Movie, Some(2024), 0.0)],
        );

        assert_eq!(hub.search("some").unwrap().items.len(), 2);
    }

    #[test]
    fn search_promotes_episodes_to_their_series() {
        let mut episode = hit(
            "a",
            "e1",
            "第 3 集",
            crate::models::MediaKind::Episode,
            None,
            0.0,
        );
        episode.parent_id = Some("show-1".into());
        episode.parent_title = Some("某部剧".into());

        let mut other = hit(
            "b",
            "s-9",
            "某部剧",
            crate::models::MediaKind::Series,
            None,
            0.0,
        );
        other.episode_count = Some(24);

        let hub = hub_with(vec![episode], vec![other]);
        let result = hub.search("某部剧").unwrap();

        assert_eq!(result.items.len(), 1);
        assert_eq!(result.items[0].id, "a:show-1");
        assert_eq!(result.items[0].kind, crate::models::MediaKind::Series);
        assert_eq!(result.items[0].sources.len(), 2);
    }

    #[test]
    fn search_merges_promoted_episodes_with_conflicting_years() {
        let mut first = hit(
            "a",
            "e1",
            "第 1 集",
            crate::models::MediaKind::Episode,
            Some(2019),
            0.0,
        );
        first.parent_id = Some("season-4".into());
        first.parent_title = Some("某部剧".into());

        let mut second = hit(
            "a",
            "e2",
            "第 2 集",
            crate::models::MediaKind::Episode,
            Some(2020),
            0.0,
        );
        second.parent_id = Some("season-4".into());
        second.parent_title = Some("某部剧".into());

        let hub = hub_with(vec![first, second], vec![]);
        let result = hub.search("某部剧").unwrap();

        assert_eq!(result.items.len(), 1);
        assert_eq!(result.items[0].id, "a:season-4");
    }

    #[test]
    fn search_counts_one_source_once_when_it_returns_series_and_its_season() {
        // 飞牛搜索「赘婿无双」会同时给剧和它的季：两条 id 不同、标题和集数一样。
        let mut series = hit(
            "a",
            "s1",
            "赘婿无双",
            crate::models::MediaKind::Series,
            Some(2023),
            0.0,
        );
        series.local_episode_count = Some(69);
        let mut season = hit(
            "a",
            "s2",
            "赘婿无双",
            crate::models::MediaKind::Season,
            None,
            0.0,
        );
        season.local_episode_count = Some(69);

        // 季的明确父级与同一来源的剧条目重复。
        season.parent_id = Some("s1".into());
        let hub = hub_with(vec![season, series], vec![]);
        let result = hub.search("赘婿无双").unwrap();

        assert_eq!(result.items.len(), 1);
        let item = &result.items[0];
        assert_eq!(item.kind, crate::models::MediaKind::Series);
        assert_eq!(item.sources.len(), 1);
        assert_eq!(item.sources[0].item_id, "a:s1");
        assert_eq!(item.sources[0].source_name, "a");
    }

    #[test]
    fn item_sources_has_one_row_per_source() {
        let mut series = hit(
            "a",
            "s1",
            "赘婿无双",
            crate::models::MediaKind::Series,
            Some(2023),
            0.0,
        );
        series.local_episode_count = Some(69);
        let mut season = hit(
            "a",
            "s2",
            "赘婿无双",
            crate::models::MediaKind::Season,
            None,
            0.0,
        );
        season.local_episode_count = Some(69);

        season.parent_id = Some("s1".into());
        let hub = hub_with(vec![series, season], vec![]);
        let rows = hub.item_sources("a:s1").unwrap();

        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].item_id, "a:s1");
        assert_eq!(rows[0].source_id, "a");
    }

    #[test]
    fn item_sources_lists_the_same_movie_on_every_source() {
        let hub = hub_with(
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            vec![hit("b", "2", "some.movie.2023.2160p", crate::models::MediaKind::Movie, Some(2023), 0.0)],
        );

        let rows = hub.item_sources("a:1").unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0].item_id, "a:1");
        assert_eq!(rows[1].item_id, "b:2");
        assert_eq!(rows[1].source_name, "b");
    }

    #[test]
    fn work_identity_requires_a_shared_namespace_and_no_conflicts() {
        let mut a = hit("a","1","同名",MediaKind::Movie,Some(2024),0.0);
        let mut b = hit("b","2","同名",MediaKind::Movie,Some(2024),0.0);
        b.tmdb_id=None;
        assert!(!GroupKey::of(&a).matches(&GroupKey::of(&b)));
        a.imdb_id=Some("tt1234567".into());
        b.imdb_id=a.imdb_id.clone();
        assert!(GroupKey::of(&a).matches(&GroupKey::of(&b)));
        b.tmdb_id=Some("9".into());
        assert!(!GroupKey::of(&a).matches(&GroupKey::of(&b)));
        b.tmdb_id=a.tmdb_id.clone();
        b.kind=MediaKind::Series;
        assert!(!GroupKey::of(&a).matches(&GroupKey::of(&b)));
        a.kind=MediaKind::Episode;
        b.kind=MediaKind::Episode;
        assert!(!GroupKey::of(&a).matches(&GroupKey::of(&b)));
    }

    #[test]
    fn specials_and_unknown_seasons_do_not_match_regular_episodes() {
        let mut e=hit("a","special","特别篇",MediaKind::Episode,None,0.0);
        e.episode_number=Some(1);
        assert_eq!(discovery::episode_coordinates(&e),None);
        e.season_number=Some(0);
        assert_eq!(discovery::episode_coordinates(&e),Some((0,1)));
        e.season_number=Some(3);
        e.episode_number=Some(4);
        assert_eq!(discovery::episode_coordinates(&e),Some((3,4)));
    }

    #[test]
    fn discovery_never_broadens_unavailable_or_selected_scopes() {
        let hub = hub_with(vec![hit("a","1","A",MediaKind::Movie,None,0.0)],
            vec![hit("b","1","B",MediaKind::Movie,None,0.0)]);
        let result=|source:&str| serde_json::to_value(hub.discover(&serde_json::json!({
            "sources":[source],"libraries":[],"query":"A","offset":0,"limit":20
        }).to_string()).unwrap()).unwrap();
        assert_eq!(result("a")["items"][0]["sources"].as_array().unwrap().len(),1);
        assert_eq!(result("b")["items"][0]["id"],"b:1");
        assert_eq!(result("deleted")["items"],serde_json::json!([]));
        assert!(!result("deleted")["errors"].as_array().unwrap().is_empty());
    }
    #[test]
    fn discovery_cursor_binds_filters_and_forwards_source_cursor() {
        fn make_page(label: &str, page: i32, page_size: i32, options: &ListQuery) -> Paged<MediaItem> {
            let genre = options.filters.get("genre").and_then(|value| value.as_str()).unwrap_or("-");
            let cursor = options.cursor.as_deref().unwrap_or("-");
            let more = page < 3;
            Paged {
                items: vec![MediaItem {
                    id: format!("{label}-{page}"),
                    title: format!("{label}|{page}|{genre}|{cursor}"),
                    kind: MediaKind::Movie,
                    ..MediaItem::default()
                }],
                total: if more { -1 } else { 3 },
                page,
                page_size,
                has_more: Some(more),
                next_cursor: more.then(|| format!("source-{}", page + 1)),
                meta: Some(crate::models::SearchMeta {
                    indexed_count: Some(i64::from(page)),
                    total_count: Some(3),
                    indexing: Some(more),
                    degraded: None,
                }),
            }
        }

        struct CursorStub;
        impl MediaSource for CursorStub {
            fn kind(&self) -> &'static str { "custom" }
            fn name(&self) -> &str { "cursor" }
            fn login(&mut self) -> Result<()> { Ok(()) }
            fn libraries(&self) -> Result<Vec<MediaLibrary>> {
                Ok(vec![MediaLibrary {
                    id: "lib".into(),
                    title: "影视".into(),
                    source_id: "cursor".into(),
                    poster_path: None,
                    item_count: None,
                    category: "Movie".into(),
                }])
            }
            fn items(&self, _library_id: &str, page: i32, page_size: i32, options: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(make_page("list", page, page_size, options))
            }
            fn search_library(&self, _library_id: &str, query: &str, page: i32, page_size: i32, options: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(make_page(query, page, page_size, options))
            }
            fn children(&self, _parent_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
                Ok(Paged::empty(page, page_size))
            }
            fn search(&self, _query: &str) -> Result<Vec<MediaItem>> { Ok(Vec::new()) }
            fn detail(&self, _item_id: &str) -> Result<MediaDetail> { Err(MediaError::Other("stub".into())) }
            fn records(&self) -> Result<Vec<PlayRecord>> { Ok(Vec::new()) }
            fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> { Ok(()) }
            fn play_source(&self, _item_id: &str) -> Result<PlaySource> { Err(MediaError::Other("stub".into())) }
            fn image_source(&self, _path: &str) -> Result<ImageSource> { Err(MediaError::Other("stub".into())) }
        }

        let mut hub = MediaHub::new();
        hub.add_source("cursor", Box::new(CursorStub)).unwrap();
        let request = |cursor: Option<String>, genre: &str| serde_json::json!({
            "query": "A",
            "sources": [],
            "libraries": ["cursor:lib"],
            "offset": 0,
            "limit": 1,
            "filters": { "genre": genre },
            "cursor": cursor,
        });
        let discover = |payload: serde_json::Value| {
            serde_json::to_value(hub.discover(&payload.to_string()).unwrap()).unwrap()
        };

        let first = discover(request(None, "drama"));
        assert_eq!(first["meta"], serde_json::json!({"indexedCount": 1, "totalCount": 3, "indexing": true}));
        assert!(first["items"][0]["title"].as_str().unwrap().contains("A|1|drama|-"));
        let cursor = first["nextCursor"].as_str().expect("第一页应返回聚合游标").to_owned();
        let second = discover(request(Some(cursor.clone()), "drama"));
        assert!(second["items"][0]["title"].as_str().unwrap().contains("A|2|drama|source-2"));
        assert!(second["nextCursor"].as_str().is_some());
        let last = discover(request(Some(second["nextCursor"].as_str().unwrap().to_owned()), "drama"));
        assert_eq!(last["meta"], serde_json::json!({"indexedCount": 3, "totalCount": 3, "indexing": false}));
        assert!(last.get("nextCursor").is_none());
        assert_eq!(discover(request(Some(cursor.clone()), "drama")), second);

        assert!(hub.discover(&request(Some(cursor.clone()), "comedy").to_string()).is_err());
        assert!(hub.discover(&serde_json::json!({
            "query": "A", "sources": ["cursor"], "libraries": [],
            "offset": 0, "limit": 1, "cursor": cursor,
        }).to_string()).is_err());
        let mut mixed = request(Some(first["nextCursor"].as_str().unwrap().to_owned()), "drama");
        mixed["offset"] = serde_json::json!(1);
        assert!(hub.discover(&mixed.to_string()).is_err());
    }

    #[test]
    fn item_sources_still_has_the_entry_when_search_misses_it() {
        let hub = hub_with(
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            vec![hit("b", "2", "Other Movie", crate::models::MediaKind::Movie, Some(2024), 0.0)],
        );

        let rows = hub.item_sources("a:1").unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].item_id, "a:1");
    }

    /// 列表接口的片长是 0 时（飞牛短剧），进度要退到播放源现算：
    /// 否则同一个源在「只连一个源」和「连了多个源」两种情况下显示不一致
    /// （前者「看过 30%」、后者「未看」）。
    #[test]
    fn item_sources_falls_back_to_the_play_source_for_the_own_row() {
        let hub = hub_with(
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            vec![hit("b", "2", "some.movie.2023.2160p", crate::models::MediaKind::Movie, Some(2023), 0.0)],
        );

        let rows = hub.item_sources("a:1").unwrap();
        let own = rows.iter().find(|row| row.source_id == "a").unwrap();
        // Mock 的播放源固定是 30 / 100。
        assert!((own.progress - 0.3).abs() < 1e-9, "{}", own.progress);
    }

    /// 飞牛标已看后会把续播点 ts 清零，播放源现算就成了 0，「资源」卡会显示「未看」，
    /// 和顶部按钮（读 is_watched）打架。已看完时这一行要按 is_watched 显示成 100%。
    #[test]
    fn item_sources_counts_a_watched_item_as_fully_watched() {
        // 单源：飞牛标已看 + ts 清零。
        let mut hub = MediaHub::new();
        hub.add_source(
            "fnos",
            Mock::watched(
                "fnos",
                vec![hit("fnos", "1", "黑", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            ),
        )
        .unwrap();

        let rows = hub.item_sources("fnos:1").unwrap();
        assert_eq!(rows.len(), 1);
        assert!((rows[0].progress - 1.0).abs() < 1e-9, "{}", rows[0].progress);
    }

    /// 多源分支同样按 is_watched 兜底：当前源已看完（ts 清零）也要显示成看完，
    /// 不能因为播放源进度是 0 就退回「未看」。
    #[test]
    fn item_sources_counts_a_watched_item_as_fully_watched_multi_source() {
        let mut hub = MediaHub::new();
        hub.add_source(
            "a",
            Mock::watched(
                "a",
                vec![hit("a", "1", "黑", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            ),
        )
        .unwrap();
        hub.add_source("b", Mock::with_hits("b", vec![])).unwrap();

        let rows = hub.item_sources("a:1").unwrap();
        let own = rows.iter().find(|row| row.source_id == "a").unwrap();
        assert!((own.progress - 1.0).abs() < 1e-9, "{}", own.progress);
    }

    /// 标记已看的写读同口径：`set_watched` 写回后 hub 失效详情 /
    /// 搜索缓存，重读「资源」行必须按 is_watched 兜底成看完——飞牛标已看会把
    /// 续播点 ts 清零，只看播放进度会把这一行算成「未看」，和动作行按钮打架。
    #[test]
    fn marking_watched_then_sources_report_full_progress() {
        let mock = Mock {
            tag: "a",
            hits: vec![hit("a", "1", "黑", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            fail_search: false,
            is_watched: None,
            play_position: 0,
            marked_watched: Default::default(),
            detail_calls: Default::default(),
            search_calls: Default::default(),
            info_calls: Default::default(),
        };
        let mut hub = MediaHub::new();
        hub.add_source("a", Box::new(mock)).unwrap();

        // 标之前：没进度也没标记，源行是「未看」。
        let rows = hub.item_sources("a:1").unwrap();
        assert!(rows[0].progress.abs() < 1e-9, "{}", rows[0].progress);

        hub.set_watched("a:1", true).unwrap();

        // 标之后：ts 仍是 0（飞牛清零），源行按 is_watched 兜底成看完。
        let rows = hub.item_sources("a:1").unwrap();
        assert!((rows[0].progress - 1.0).abs() < 1e-9, "{}", rows[0].progress);
    }

    /// 多源时只动被标的那个源：其它源的行保持搜索给的进度，不被已看态污染。
    #[test]
    fn marking_watched_on_one_source_leaves_other_rows_as_is() {
        let mut hub = MediaHub::new();
        hub.add_source(
            "a",
            Mock::with_hits(
                "a",
                vec![hit("a", "1", "黑", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            ),
        )
        .unwrap();
        hub.add_source(
            "b",
            Mock::with_hits(
                "b",
                vec![hit("b", "1", "黑", crate::models::MediaKind::Movie, Some(2023), 0.5)],
            ),
        )
        .unwrap();

        hub.set_watched("a:1", true).unwrap();

        let rows = hub.item_sources("a:1").unwrap();
        let own = rows.iter().find(|row| row.source_id == "a").unwrap();
        let other = rows.iter().find(|row| row.source_id == "b").unwrap();
        assert!((own.progress - 1.0).abs() < 1e-9, "{}", own.progress);
        assert!((other.progress - 0.5).abs() < 1e-9, "{}", other.progress);
    }

    #[test]
    fn item_sources_skips_a_single_episode() {
        let hub = hub_with(
            vec![hit("a", "e1", "第 3 集", crate::models::MediaKind::Episode, None, 0.0)],
            Vec::new(),
        );

        assert!(hub.item_sources("a:e1").unwrap().is_empty());
    }

    /// 只连一个源时不再按标题搜一遍（飞牛约 1 秒），但那一行仍要列出来：
    /// 两端 UI 都按「单源也显示」写的，用户要看到这部片在哪个库。
    #[test]
    fn item_sources_keeps_the_row_for_a_single_source() {
        let (mock, _, search_calls) = counting(
            "a",
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, Some(2023), 0.0)],
            false,
        );
        let mut hub = MediaHub::new();
        hub.add_source("a", mock).unwrap();

        let rows = hub.item_sources("a:1").unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].item_id, "a:1");
        assert_eq!(rows[0].source_id, "a");
        // 进度从播放源现算（30/100），不是「未看」。
        assert!((rows[0].progress - 0.3).abs() < 0.001);
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 0);
    }

    /// 详情缓存：重复进详情只问服务器一次；标记看完之后要失效。
    #[test]
    fn detail_cache_hits_until_watched_changes() {
        let (mock, detail_calls, _) = counting(
            "a",
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, None, 0.0)],
            false,
        );
        let mut hub = MediaHub::new();
        hub.add_source("a", mock).unwrap();

        hub.detail("a:1").unwrap();
        hub.detail("a:1").unwrap();
        assert_eq!(detail_calls.load(std::sync::atomic::Ordering::SeqCst), 1);

        hub.set_watched("a:1", true).unwrap();
        hub.detail("a:1").unwrap();
        assert_eq!(detail_calls.load(std::sync::atomic::Ordering::SeqCst), 2);
    }

    /// 播放回写之后详情缓存要清：回写的是**集**、缓存的是**剧**，id 对不上，
    /// 所以整批清（Windows 看完一集回详情，「继续观看」才不会还指着上一集）。
    #[test]
    fn reporting_progress_clears_cached_details() {
        let (mock, detail_calls, _) = counting(
            "a",
            vec![hit("a", "1", "Some Series", crate::models::MediaKind::Series, None, 0.0)],
            false,
        );
        let mut hub = MediaHub::new();
        hub.add_source("a", mock).unwrap();

        hub.detail("a:1").unwrap();
        hub.report_progress("a:e5", 100, 1000).unwrap();
        hub.detail("a:1").unwrap();
        assert_eq!(detail_calls.load(std::sync::atomic::Ordering::SeqCst), 2);
    }

    #[test]
    fn successful_search_is_cached() {
        let (mock, _, search_calls) = counting(
            "a",
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, None, 0.0)],
            false,
        );
        let mut hub = MediaHub::new();
        hub.add_source("a", mock).unwrap();

        hub.search("some").unwrap();
        hub.search("some").unwrap();
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    /// `media_bundle` 命中媒体信息缓存时只取播放源，但仍要把缓存里的
    /// 轨道清单回填给界面（详情页不能因为「命中缓存」就少一块信息）。
    #[test]
    fn media_bundle_reuses_cached_info_and_still_returns_it() {
        let info_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mock = Mock {
            tag: "a",
            hits: vec![hit("a", "1", "Some Movie",
                           crate::models::MediaKind::Movie, None, 0.0)],
            fail_search: false,
            is_watched: None,
            play_position: 30,
            marked_watched: Default::default(),
            detail_calls: Default::default(),
            search_calls: Default::default(),
            info_calls: info_calls.clone(),
        };
        let mut hub = MediaHub::new();
        hub.add_source("a", Box::new(mock)).unwrap();

        // 第一次：媒体信息 + 播放源都取，轨道清单进 30 分钟缓存。
        let first = hub.media_bundle("a:1").unwrap();
        assert!(first.info.is_some());
        assert!(first.play.is_some());
        assert_eq!(info_calls.load(std::sync::atomic::Ordering::SeqCst), 1);

        // 第二次：命中缓存，只取播放源，info 从缓存回填。
        let second = hub.media_bundle("a:1").unwrap();
        assert!(second.info.is_some());
        assert!(second.play.is_some());
        assert_eq!(info_calls.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    /// 回写进度 / 标记看完之后搜索缓存也要失效：`item_sources` 的当前源
    /// 进度优先取搜索结果，不清就会在「资源」卡上停旧值直到 TTL 到期。
    #[test]
    fn reporting_progress_clears_cached_search() {
        let (mock, _, search_calls) = counting(
            "a",
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, None, 0.0)],
            false,
        );
        let mut hub = MediaHub::new();
        hub.add_source("a", mock).unwrap();

        hub.search("some").unwrap();
        hub.search("some").unwrap();
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 1);

        hub.report_progress("a:1", 30, 100).unwrap();
        hub.search("some").unwrap();
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 2);

        hub.set_watched("a:1", true).unwrap();
        hub.search("some").unwrap();
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 3);
    }

    /// 进度上报只清当前源的详情 / 搜索；infos（轨道不变）和 identities
    /// （每 10 秒上报都要用）不能被一起清掉，否则本地 / 自定义源每次都重查详情。
    #[test]
    fn progress_report_keeps_info_and_identity_cache_for_that_source() {
        let hits = vec![hit(
            "a",
            "1",
            "Some Movie",
            crate::models::MediaKind::Movie,
            Some(2023),
            0.0,
        )];
        let (mock, detail_calls, search_calls, info_calls) = counting_all("a", hits);
        let mut hub = MediaHub::new();
        hub.add_source("a", mock).unwrap();

        hub.detail("a:1").unwrap();
        hub.search("some").unwrap();
        hub.media_info("a:1").unwrap();
        let before = hub.content_identity("a:1");
        assert_eq!(before.content_key, "tmdb:movie:157336");
        assert_eq!(detail_calls.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(info_calls.load(std::sync::atomic::Ordering::SeqCst), 1);

        hub.report_progress("a:1", 30, 100).unwrap();

        assert_eq!(hub.content_identity("a:1").content_key, before.content_key);
        assert_eq!(
            detail_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "identity 命中不应重新查详情"
        );
        hub.media_info("a:1").unwrap();
        assert_eq!(
            info_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "媒体信息缓存应保留"
        );

        hub.detail("a:1").unwrap();
        assert_eq!(detail_calls.load(std::sync::atomic::Ordering::SeqCst), 2);
        hub.search("some").unwrap();
        assert_eq!(search_calls.load(std::sync::atomic::Ordering::SeqCst), 2);
    }

    /// 源替换才清该源全部四类缓存，且不影响其它源。
    #[test]
    fn replace_entry_clears_only_replaced_source_caches() {
        let a_hits = vec![hit(
            "a",
            "1",
            "Some Movie",
            crate::models::MediaKind::Movie,
            Some(2023),
            0.0,
        )];
        let b_hits = vec![hit(
            "b",
            "1",
            "Some Movie",
            crate::models::MediaKind::Movie,
            Some(2023),
            0.0,
        )];
        let (a_old, _, _, _) = counting_all("a", a_hits.clone());
        let (b, b_detail, b_search, b_info) = counting_all("b", b_hits);
        let mut hub = MediaHub::new();
        hub.add_source("a", a_old).unwrap();
        hub.add_source("b", b).unwrap();

        hub.detail("a:1").unwrap();
        hub.detail("b:1").unwrap();
        hub.media_info("a:1").unwrap();
        hub.media_info("b:1").unwrap();
        hub.search("some").unwrap();
        assert_eq!(hub.content_identity("b:1").content_key, "tmdb:movie:157336");

        let (a_new, a_detail, a_search, a_info) = counting_all("a", a_hits);
        hub.add_source("a", a_new).unwrap();

        // a 的 identities / details 已清：fnos 没有详情缓存时退化成来源身份。
        assert_eq!(hub.content_identity("a:1").content_key, "src:a:1");
        hub.detail("a:1").unwrap();
        hub.media_info("a:1").unwrap();
        hub.search("some").unwrap();
        assert_eq!(a_detail.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(a_info.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(a_search.load(std::sync::atomic::Ordering::SeqCst), 1);

        // b 的四类缓存全部保留。
        assert_eq!(hub.content_identity("b:1").content_key, "tmdb:movie:157336");
        hub.detail("b:1").unwrap();
        hub.media_info("b:1").unwrap();
        hub.search("some").unwrap();
        assert_eq!(b_detail.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(b_info.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(b_search.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    /// 放锁后的旧快照查询晚回来时不能把替换前源的数据写回共享缓存。
    #[test]
    fn stale_snapshot_cannot_backfill_cache_after_source_replace() {
        let (old, old_detail, old_search, old_info) = counting_all(
            "a",
            vec![hit(
                "a",
                "1",
                "旧片",
                crate::models::MediaKind::Movie,
                None,
                0.0,
            )],
        );
        let mut hub = MediaHub::new();
        hub.add_source("a", old).unwrap();
        let snapshot = hub.snapshot();

        let (new, new_detail, new_search, new_info) = counting_all(
            "a",
            vec![hit(
                "a",
                "1",
                "新片",
                crate::models::MediaKind::Movie,
                None,
                0.0,
            )],
        );
        hub.add_source("a", new).unwrap();

        // 旧快照把四类缓存都读了一遍：结果给旧调用方，但不能回填共享缓存。
        let stale = snapshot.detail("a:1").unwrap();
        assert_eq!(stale.title, "旧片");
        assert_eq!(snapshot.search("some").unwrap().items[0].title, "旧片");
        snapshot.media_info("a:1").unwrap();
        assert_eq!(snapshot.content_identity("a:1").content_key, "src:a:1");
        assert_eq!(old_detail.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(old_search.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(old_info.load(std::sync::atomic::Ordering::SeqCst), 1);

        let fresh = hub.detail("a:1").unwrap();
        assert_eq!(fresh.title, "新片");
        assert_eq!(new_detail.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(
            hub.content_identity("a:1").content_key,
            "tmdb:movie:157336",
            "旧快照不能把旧身份写进 identities 缓存"
        );
        hub.media_info("a:1").unwrap();
        assert_eq!(new_info.load(std::sync::atomic::Ordering::SeqCst), 1);
        assert_eq!(hub.search("some").unwrap().items[0].title, "新片");
        assert_eq!(new_search.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    /// 有源失败时搜索结果不进缓存：源抖一下不该让「资源」少一行整整两分钟。
    #[test]
    fn failed_search_is_not_cached() {
        let (good, _, _) = counting(
            "a",
            vec![hit("a", "1", "Some Movie", crate::models::MediaKind::Movie, None, 0.0)],
            false,
        );
        let (bad, _, bad_calls) = counting("b", Vec::new(), true);
        let mut hub = MediaHub::new();
        hub.add_source("a", good).unwrap();
        hub.add_source("b", bad).unwrap();

        assert_eq!(hub.search("some").unwrap().failed.len(), 1);
        assert_eq!(hub.search("some").unwrap().failed.len(), 1);
        assert_eq!(bad_calls.load(std::sync::atomic::Ordering::SeqCst), 2);
    }

    #[test]
    fn search_reports_failed_sources_without_dropping_the_rest() {
        let mut hub = MediaHub::new();
        hub.add_source("a", Mock::with_hits("a", vec![hit(
            "a",
            "1",
            "Some Movie",
            crate::models::MediaKind::Movie,
            Some(2023),
            0.0,
        )]))
        .unwrap();
        hub.add_source("b", Mock::failing("b")).unwrap();

        let result = hub.search("some").unwrap();
        assert_eq!(result.items.len(), 1);
        assert_eq!(result.failed.len(), 1);
        assert_eq!(result.failed[0].source_id, "b");
        assert!(result.failed[0].error.contains("500"));
    }

    fn two_sources() -> MediaHub {
        let mut hub = MediaHub::new();
        hub.add_source("a", Mock::boxed("a")).unwrap();
        hub.add_source("b", Mock::boxed("b")).unwrap();
        hub
    }

    #[test]
    fn libraries_are_merged_and_prefixed() {
        let libs = two_sources().libraries().unwrap();
        assert_eq!(libs.len(), 2);
        assert_eq!(libs[0].id, "a:lib-a");
        assert_eq!(libs[0].source_id, "a");
        assert_eq!(libs[0].poster_path.as_deref(), Some("a:/p.webp"));
        assert_eq!(libs[1].id, "b:lib-b");
    }

    #[test]
    fn scoped_libraries_only_include_selected_entry() {
        let hub = two_sources();
        let libs = hub.source_libraries("a").unwrap();
        assert_eq!(libs.len(), 1);
        assert_eq!(libs[0].source_id, "a");
        assert_eq!(libs[0].id, "a:lib-a");
        assert_eq!(libs[0].poster_path.as_deref(), Some("a:/p.webp"));
        assert!(hub.source_libraries("missing").is_err());
    }

    #[test]
    fn duplicate_library_titles_stay_clean() {
        // 两个源都叫「影视」：核心不再拼源名（来源由 UI 决定要不要标），
        // id 仍然带源前缀，按下哪张卡依然不会走错。
        let libs = two_sources().libraries().unwrap();
        assert_eq!(libs[0].title, "影视");
        assert_eq!(libs[1].title, "影视");
        assert_eq!(libs[0].source_id, "a");
        assert_eq!(libs[1].source_id, "b");
    }

    #[test]
    fn items_go_back_to_the_right_source() {
        let hub = two_sources();

        let page = hub.items("b:lib-b", 1, 60, &ListQuery::default()).unwrap();
        assert_eq!(page.items[0].id, "b:1");
        assert_eq!(page.items[0].parent_id.as_deref(), Some("b:lib-b"));
        assert_eq!(page.items[0].poster_path.as_deref(), Some("b:/x.webp"));

        let kids = hub.children("a:1", 1, 60, &ListQuery::default()).unwrap();
        assert_eq!(kids.items[0].id, "a:2");
        assert_eq!(kids.items[0].parent_id.as_deref(), Some("a:1"));
    }

    #[test]
    fn detail_and_play_source_carry_prefix() {
        let hub = two_sources();

        let detail = hub.detail("a:1").unwrap();
        assert_eq!(detail.id, "a:1");
        assert_eq!(detail.poster_path.as_deref(), Some("a:/p.webp"));
        assert_eq!(detail.play_item_id.as_deref(), Some("a:3"));
        assert_eq!(detail.next_item_id.as_deref(), Some("a:4"));
        // 详情里的剧集 id 同样要加源前缀：Android 播放页直接拿它去 childrenAll / detail，
        // route() 会 split() 并拒绝没有源前缀的 id。
        assert_eq!(detail.series_id.as_deref(), Some("a:1"));

        let play = hub.play_source("b:2").unwrap();
        assert_eq!(play.item_id, "b:2");
        assert_eq!(play.url, "http://b/2");
        assert_eq!(play.poster_path.as_deref(), Some("b:/p.webp"));
    }

    #[test]
    fn records_are_merged_newest_first() {
        let records = two_sources().records().unwrap();
        assert_eq!(records.len(), 2);
        assert_eq!(records[0].item_id, "b:9");
        assert_eq!(records[1].item_id, "a:9");
        assert_eq!(records[0].series_id.as_deref(), Some("b:9"));
        assert_eq!(records[1].series_id.as_deref(), Some("a:9"));
        // 横版剧照和海报一样要带源前缀：不带的话取图会在路由处失败，
        // 继续观看卡只剩占位（2026-12-09 Windows 实测）。
        assert_eq!(records[0].backdrop_path.as_deref(), Some("b:/b.webp"));
        assert_eq!(records[1].backdrop_path.as_deref(), Some("a:/b.webp"));
    }

    // —— libraries() / records() 并行收集：顺序、失败容忍、闸门 ——

    /// 并发观察：当前在飞数与历史峰值。
    #[derive(Default)]
    struct LiveCounters {
        live: std::sync::atomic::AtomicUsize,
        peak: std::sync::atomic::AtomicUsize,
    }

    impl LiveCounters {
        fn enter(&self) {
            let now = self.live.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
            self.peak
                .fetch_max(now, std::sync::atomic::Ordering::SeqCst);
        }

        fn leave(&self) {
            self.live.fetch_sub(1, std::sync::atomic::Ordering::SeqCst);
        }
    }

    /// 并行收集用假源：可配延迟 / 失败 / 返回条数；多个源可共用一组并发计数
    /// 观察闸门。`libraries()` 与 `records()` 都走同一条收集路径，计数对两者生效。
    /// 重试相关：`script` 按次弹错（重试测试）、`calls` 记总调用次数（断言
    /// 重试次数）、`on_enter` 在取数入口回调（闸门测试记进入时刻与占用）。
    struct CollectStub {
        tag: &'static str,
        libs: usize,
        recs: usize,
        delay: Duration,
        fail_msg: Option<&'static str>,
        last_played: Option<i64>,
        counters: std::sync::Arc<LiveCounters>,
        /// 脚本化错误：每次调用按顺序弹出一个返回（弹完恢复正常）。
        /// 重试语义用它钉「瞬时错重试后成功 / 仍失败报最后的错」。
        script: Mutex<std::collections::VecDeque<MediaError>>,
        /// 总调用次数（libraries / records 共用），断言重试次数用。
        calls: std::sync::Arc<std::sync::atomic::AtomicUsize>,
        /// 取数入口回调（此时闸门槽位在手）：记录进入时刻 / 闸门占用。
        on_enter: Option<std::sync::Arc<dyn Fn() + Send + Sync>>,
    }

    impl CollectStub {
        fn new(tag: &'static str) -> Self {
            Self {
                tag,
                libs: 1,
                recs: 0,
                delay: Duration::ZERO,
                fail_msg: None,
                last_played: None,
                counters: std::sync::Arc::new(LiveCounters::default()),
                script: Mutex::new(std::collections::VecDeque::new()),
                calls: std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0)),
                on_enter: None,
            }
        }

        fn libs(mut self, n: usize) -> Self {
            self.libs = n;
            self
        }

        fn recs(mut self, n: usize) -> Self {
            self.recs = n;
            self
        }

        fn delay(mut self, d: Duration) -> Self {
            self.delay = d;
            self
        }

        fn failing(mut self, msg: &'static str) -> Self {
            self.fail_msg = Some(msg);
            self
        }

        fn last_played(mut self, ts: Option<i64>) -> Self {
            self.last_played = ts;
            self
        }

        fn counters(mut self, c: std::sync::Arc<LiveCounters>) -> Self {
            self.counters = c;
            self
        }

        /// 脚本化错误：第 1 次调用弹 `errors[0]`、第 2 次弹 `errors[1]`……
        /// 弹完恢复正常返回。重试测试用它排「瞬时错 N 次」的剧本。
        fn scripted(mut self, errors: Vec<MediaError>) -> Self {
            self.script = Mutex::new(errors.into());
            self
        }

        /// 共享的调用计数器：测试侧留一份 Arc，跑完断言总调用次数。
        fn calls(mut self, c: std::sync::Arc<std::sync::atomic::AtomicUsize>) -> Self {
            self.calls = c;
            self
        }

        /// 取数入口回调（闸门槽位在手时被调）：记进入时刻 / 闸门占用。
        fn on_enter(mut self, f: impl Fn() + Send + Sync + 'static) -> Self {
            self.on_enter = Some(std::sync::Arc::new(f));
            self
        }

        /// 取数入口的统一动作：on_enter 回调 → 并发计数 → 延迟 → 弹脚本错。
        /// 有脚本错就返回它，否则走 fail_msg / 正常返回。
        fn begin(&self) -> Option<MediaError> {
            if let Some(on_enter) = &self.on_enter {
                on_enter();
            }
            self.counters.enter();
            std::thread::sleep(self.delay);
            self.counters.leave();
            self.calls
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            self.script
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .pop_front()
        }
    }

    impl MediaSource for CollectStub {
        fn kind(&self) -> &'static str {
            "local"
        }

        fn name(&self) -> &str {
            self.tag
        }

        fn login(&mut self) -> Result<()> {
            Ok(())
        }

        fn libraries(&self) -> Result<Vec<MediaLibrary>> {
            if let Some(err) = self.begin() {
                return Err(err);
            }
            match self.fail_msg {
                Some(msg) => Err(MediaError::Other(msg.into())),
                None => Ok((0..self.libs)
                    .map(|i| MediaLibrary {
                        id: format!("lib-{}-{i}", self.tag),
                        title: format!("{}-库", self.tag),
                        source_id: self.tag.to_string(),
                        poster_path: None,
                        item_count: None,
                        category: "Movie".into(),
                    })
                    .collect()),
            }
        }

        fn records(&self) -> Result<Vec<PlayRecord>> {
            if let Some(err) = self.begin() {
                return Err(err);
            }
            match self.fail_msg {
                Some(msg) => Err(MediaError::Other(msg.into())),
                None => Ok((0..self.recs)
                    .map(|i| PlayRecord {
                        item_id: format!("r{i}"),
                        title: format!("{}-r{i}", self.tag),
                        source_id: self.tag.to_string(),
                        series_title: None,
                        parent_id: None,
                        series_id: None,
                        season_number: None,
                        episode_number: None,
                        poster_path: None,
                        backdrop_path: None,
                        position_seconds: 0,
                        duration_seconds: 100,
                        last_played: self.last_played,
                    })
                    .collect()),
            }
        }

        fn items(
            &self,
            _library_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }

        fn children(
            &self,
            _parent_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }

        fn search(&self, _query: &str) -> Result<Vec<MediaItem>> {
            Ok(Vec::new())
        }

        fn detail(&self, _item_id: &str) -> Result<MediaDetail> {
            Err(MediaError::Other("stub".into()))
        }

        fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> {
            Ok(())
        }

        fn play_source(&self, _item_id: &str) -> Result<PlaySource> {
            Err(MediaError::Other("stub".into()))
        }

        fn image_source(&self, _path: &str) -> Result<ImageSource> {
            Err(MediaError::Other("stub".into()))
        }
    }

    #[test]
    fn collect_keeps_entry_order_not_completion_order() {
        // 第一个源最慢：若按「谁先完成谁先出」排序，a 会跑到最后。
        let mut hub = MediaHub::new();
        hub.add_source(
            "a",
            Box::new(
                CollectStub::new("a")
                    .libs(2)
                    .delay(Duration::from_millis(150)),
            ),
        )
        .unwrap();
        hub.add_source("b", Box::new(CollectStub::new("b").libs(2)))
            .unwrap();
        hub.add_source(
            "c",
            Box::new(
                CollectStub::new("c")
                    .libs(2)
                    .delay(Duration::from_millis(50)),
            ),
        )
        .unwrap();

        let libs = hub.libraries().unwrap();
        let ids: Vec<&str> = libs.iter().map(|lib| lib.id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "a:lib-a-0",
                "a:lib-a-1",
                "b:lib-b-0",
                "b:lib-b-1",
                "c:lib-c-0",
                "c:lib-c-1"
            ]
        );
    }

    #[test]
    fn collect_caps_concurrency_and_runs_faster_than_serial() {
        // 8 源 × 150ms：串行基线 1.2s；闸门 4 分两批，约 300ms。
        const TAGS: [&str; 8] = ["s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7"];
        let counters = std::sync::Arc::new(LiveCounters::default());
        let mut hub = MediaHub::new();
        for tag in TAGS {
            hub.add_source(
                tag,
                Box::new(
                    CollectStub::new(tag)
                        .delay(Duration::from_millis(150))
                        .counters(counters.clone()),
                ),
            )
            .unwrap();
        }

        let started = Instant::now();
        let libs = hub.libraries().unwrap();
        let elapsed = started.elapsed();

        assert_eq!(libs.len(), TAGS.len());
        let peak = counters.peak.load(std::sync::atomic::Ordering::SeqCst);
        assert!(peak >= 2, "源没有真正并行，峰值并发 {peak}");
        assert!(
            peak <= COLLECT_CONCURRENCY,
            "闸门失效，峰值并发 {peak} 超过 {}",
            COLLECT_CONCURRENCY
        );
        // 串行基线 8 × 150ms = 1.2s；留足余量防误报。
        assert!(
            elapsed < Duration::from_millis(900),
            "并行没有生效，耗时 {:?}",
            elapsed
        );
    }

    #[test]
    fn collect_skips_failed_sources_and_errors_only_when_all_fail() {
        let mut hub = MediaHub::new();
        hub.add_source("a", Box::new(CollectStub::new("a")))
            .unwrap();
        hub.add_source("bad", Box::new(CollectStub::new("bad").failing("接口 503")))
            .unwrap();
        hub.add_source("c", Box::new(CollectStub::new("c")))
            .unwrap();

        // 单源失败不拖垮整体：其余两个源的库照常回来，且保持源顺序。
        let libs = hub.libraries().unwrap();
        assert_eq!(libs.len(), 2);
        assert_eq!(libs[0].id, "a:lib-a-0");
        assert_eq!(libs[1].id, "c:lib-c-0");

        // 全失败才报错，报的是最后一个失败源的错（按源顺序，与串行版一致）。
        let mut all_bad = MediaHub::new();
        all_bad
            .add_source("x", Box::new(CollectStub::new("x").failing("boom-x")))
            .unwrap();
        all_bad
            .add_source("y", Box::new(CollectStub::new("y").failing("boom-y")))
            .unwrap();
        let err = all_bad.libraries().unwrap_err().to_string();
        assert!(err.contains("boom-y"), "{err}");
    }

    #[test]
    fn libraries_with_errors_keeps_failed_source_reason() {
        // 有源成功时 libraries() 会跳过失败源（不让坏源拖垮整体）；带失败清单的
        // 口径要把失败源 id 与原因一并带回，界面据此解释「已连接但没内容」。
        let mut hub = MediaHub::new();
        hub.add_source("a", Box::new(CollectStub::new("a")))
            .unwrap();
        hub.add_source(
            "bad",
            Box::new(CollectStub::new("bad").failing("api error 403: TELEGRAM_NOT_BOUND")),
        )
        .unwrap();
        hub.add_source("c", Box::new(CollectStub::new("c")))
            .unwrap();

        let (libs, errors) = hub.libraries_with_errors().unwrap();
        assert_eq!(libs.len(), 2);
        assert_eq!(libs[0].id, "a:lib-a-0");
        assert_eq!(libs[1].id, "c:lib-c-0");
        assert_eq!(errors.len(), 1);
        assert_eq!(errors[0].source_id, "bad");
        assert!(errors[0].error.contains("TELEGRAM_NOT_BOUND"), "{}", errors[0].error);

        // 全部成功：失败清单为空。
        let mut ok_hub = MediaHub::new();
        ok_hub
            .add_source("a", Box::new(CollectStub::new("a")))
            .unwrap();
        let (libs, errors) = ok_hub.libraries_with_errors().unwrap();
        assert_eq!(libs.len(), 1);
        assert!(errors.is_empty());

        // 全部失败：libraries() 仍按原口径报错；带失败清单的口径把每个源的原因
        // 都带回（不只剩最后一个），调用方照样能展示。
        let mut all_bad = MediaHub::new();
        all_bad
            .add_source("x", Box::new(CollectStub::new("x").failing("boom-x")))
            .unwrap();
        all_bad
            .add_source("y", Box::new(CollectStub::new("y").failing("boom-y")))
            .unwrap();
        assert!(all_bad.libraries().is_err());
        let (libs, errors) = all_bad.libraries_with_errors().unwrap();
        assert!(libs.is_empty());
        assert_eq!(
            errors.iter().map(|e| e.source_id.as_str()).collect::<Vec<_>>(),
            vec!["x", "y"]
        );
        assert!(errors[0].error.contains("boom-x"), "{}", errors[0].error);
        assert!(errors[1].error.contains("boom-y"), "{}", errors[1].error);
    }

    /// 前后对比：串行基线（按源顺序逐个问，等价旧 collect 的取数路径）vs
    /// 现在的并行 collect。3 源各模拟 800ms 网络延迟：串行 ≈ 2.4s，
    /// 并行 ≈ 0.8s（最慢单源封顶）。
    #[test]
    fn collect_speedup_vs_serial_baseline() {
        const TAGS: [&str; 3] = ["n-a", "n-b", "n-c"];
        let mut stubs = Vec::new();
        for tag in TAGS {
            stubs.push(CollectStub::new(tag).delay(Duration::from_millis(800)));
        }

        // 串行基线：旧 collect 的口径——逐源顺序问。
        let started = Instant::now();
        let mut serial = 0;
        for stub in &stubs {
            serial += MediaSource::libraries(stub).unwrap().len();
        }
        let serial_elapsed = started.elapsed();

        let mut hub = MediaHub::new();
        for (tag, stub) in TAGS.iter().zip(stubs) {
            hub.add_source(tag, Box::new(stub)).unwrap();
        }
        let started = Instant::now();
        let libs = hub.libraries().unwrap();
        let parallel_elapsed = started.elapsed();

        assert_eq!(libs.len(), serial);
        println!(
            "串行基线 {:.0}ms → 并行 {:.0}ms（3 源 × 800ms 延迟）",
            serial_elapsed.as_millis(),
            parallel_elapsed.as_millis()
        );
        // 并行应显著快于串行（下限是最慢单源）；留余量防误报。
        assert!(
            parallel_elapsed < serial_elapsed / 2,
            "并行没有显著快于串行：serial {serial_elapsed:?} vs parallel {parallel_elapsed:?}"
        );
    }

    /// `libraries()` 直接 panic 的假源：钉死「worker panic 按该源失败处理」。
    /// 同时防未来重构把 panic 静默改成穿透（串行旧口径）或拖垮整体。
    struct PanickingStub {
        /// 调用次数：panic 不该被重试（重试只看返回的 Err，unwind 跳过循环）。
        calls: std::sync::Arc<std::sync::atomic::AtomicUsize>,
    }

    impl PanickingStub {
        fn new() -> Self {
            Self {
                calls: std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0)),
            }
        }
    }

    impl MediaSource for PanickingStub {
        fn kind(&self) -> &'static str {
            "local"
        }
        fn name(&self) -> &str {
            "panicking-stub"
        }
        fn login(&mut self) -> Result<()> {
            Ok(())
        }
        fn libraries(&self) -> Result<Vec<MediaLibrary>> {
            self.calls
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            panic!("stub panic")
        }
        fn items(
            &self,
            _library_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }
        fn children(
            &self,
            _parent_id: &str,
            page: i32,
            page_size: i32,
            _query: &ListQuery,
        ) -> Result<Paged<MediaItem>> {
            Ok(Paged::empty(page, page_size))
        }
        fn search(&self, _query: &str) -> Result<Vec<MediaItem>> {
            Ok(Vec::new())
        }
        fn detail(&self, _item_id: &str) -> Result<MediaDetail> {
            Err(MediaError::Other("stub".into()))
        }
        fn records(&self) -> Result<Vec<PlayRecord>> {
            Ok(Vec::new())
        }
        fn report_progress(&self, _item_id: &str, _position: i64, _duration: i64) -> Result<()> {
            Ok(())
        }
        fn play_source(&self, _item_id: &str) -> Result<PlaySource> {
            Err(MediaError::Other("stub".into()))
        }
        fn image_source(&self, _path: &str) -> Result<ImageSource> {
            Err(MediaError::Other("stub".into()))
        }
    }

    #[test]
    fn collect_treats_panicking_source_as_failure() {
        let mixed_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut hub = MediaHub::new();
        hub.add_source("a", Box::new(CollectStub::new("a")))
            .unwrap();
        hub.add_source(
            "bad",
            Box::new(PanickingStub {
                calls: mixed_calls.clone(),
            }),
        )
        .unwrap();
        hub.add_source("c", Box::new(CollectStub::new("c")))
            .unwrap();

        // panic 的源不拖垮整体：其余两源照常回来、顺序不变。
        let libs = hub.libraries().unwrap();
        assert_eq!(libs.len(), 2);
        assert_eq!(libs[0].id, "a:lib-a-0");
        assert_eq!(libs[1].id, "c:lib-c-0");
        // panic 语义不受重试影响：panic 的源只被调一次（重试只认返回的 Err）。
        assert_eq!(
            mixed_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "panic 的源不该被重试"
        );

        // 唯一源 panic：按该源失败报错（「源内部错误」），panic 不穿透到调用方。
        // 口径与 search() 的 join Err 分支一致；实证过 scoped thread 的 join
        // Err 被消费后 scope 不再二次 panic，这里才能正常拿到返回值。
        let only_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut only = MediaHub::new();
        only.add_source(
            "bad",
            Box::new(PanickingStub {
                calls: only_calls.clone(),
            }),
        )
        .unwrap();
        let err = only.libraries().unwrap_err().to_string();
        assert!(err.contains("源内部错误"), "{err}");
        assert_eq!(
            only_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "panic 的源不该被重试"
        );
    }

    // —— 瞬时错误退避重试：成功回填 / 报最后的错 / 永久不重试 / 退避不占闸门 ——

    /// 瞬时错误重试一次后成功：按成功回填，顺序不变，只多调一次。
    #[test]
    fn collect_retries_transient_error_once_and_backfills_success() {
        let calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut hub = MediaHub::new();
        hub.add_source(
            "x",
            Box::new(
                // 真服务器实测形态：emby 403 设备上限。
                CollectStub::new("x")
                    .scripted(vec![MediaError::Api {
                        code: 403,
                        msg: "LOGIN_DEVICE_LIMIT".into(),
                    }])
                    .calls(calls.clone()),
            ),
        )
        .unwrap();
        hub.add_source("y", Box::new(CollectStub::new("y")))
            .unwrap();

        let libs = hub.libraries().unwrap();
        // 重试成功 → 成功回填：x 的库在、顺序保持（x 前 y 后）。
        assert_eq!(libs.len(), 2);
        assert_eq!(libs[0].id, "x:lib-x-0");
        assert_eq!(libs[1].id, "y:lib-y-0");
        assert_eq!(
            calls.load(std::sync::atomic::Ordering::SeqCst),
            2,
            "瞬时错误应恰好重试一次"
        );
    }

    /// 重试后仍失败：按失败上报，错误文案取最后一次。
    #[test]
    fn collect_reports_last_error_when_retry_also_fails() {
        let calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut hub = MediaHub::new();
        hub.add_source(
            "x",
            Box::new(
                // 两次都回瞬时错（fnos -8 限流）：第 2 次后不再重试。
                CollectStub::new("x")
                    .scripted(vec![
                        MediaError::Api {
                            code: -8,
                            msg: "Too many request".into(),
                        },
                        MediaError::Api {
                            code: -8,
                            msg: "Too many request（第二次）".into(),
                        },
                    ])
                    .calls(calls.clone()),
            ),
        )
        .unwrap();

        let err = hub.libraries().unwrap_err().to_string();
        // 报的是第二次的文案（第一次的「Too many request」不带「第二次」）。
        assert!(err.contains("第二次"), "应报最后一次错误：{err}");
        assert_eq!(
            calls.load(std::sync::atomic::Ordering::SeqCst),
            2,
            "只重试一次，共调用两次"
        );
    }

    /// 永久错误不重试：认证 / 权限 / 不存在 / 配置类，调用次数必须是一次。
    #[test]
    fn collect_does_not_retry_permanent_errors() {
        // Api 401 认证错误。
        let api_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut api_hub = MediaHub::new();
        api_hub.add_source(
            "x",
            Box::new(
                CollectStub::new("x")
                    .scripted(vec![MediaError::Api {
                        code: 401,
                        msg: "invalid credentials".into(),
                    }])
                    .calls(api_calls.clone()),
            ),
        )
        .unwrap();
        assert!(api_hub.libraries().is_err());
        assert_eq!(
            api_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "401 是永久错误，不该重试"
        );

        // 源类型不支持（真服务器实测文案）。
        let kind_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut kind_hub = MediaHub::new();
        kind_hub.add_source(
            "x",
            Box::new(
                CollectStub::new("x")
                    .failing("不支持的源类型：smb")
                    .calls(kind_calls.clone()),
            ),
        )
        .unwrap();
        assert!(kind_hub.libraries().is_err());
        assert_eq!(
            kind_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "源类型不支持不该重试"
        );

        // 适配器显式标注不可重试。
        let prov_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mut prov_hub = MediaHub::new();
        prov_hub.add_source(
            "x",
            Box::new(
                CollectStub::new("x")
                    .scripted(vec![MediaError::Provider {
                        code: "AUTH_FAILED",
                        message: "auth failed",
                        retryable: false,
                    }])
                    .calls(prov_calls.clone()),
            ),
        )
        .unwrap();
        assert!(prov_hub.libraries().is_err());
        assert_eq!(
            prov_calls.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "retryable=false 不该重试"
        );
    }

    /// 退避等待期间释放闸门槽位：闸门上限 1 时，退避中的源不占槽，
    /// 排队源能在退避窗口内进入（峰值不超过上限）。
    #[test]
    fn collect_releases_gate_during_backoff() {
        let counters = std::sync::Arc::new(LiveCounters::default());
        let gate = std::sync::Arc::new(crate::ffi::Gate::new(1));
        let x_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));

        // p 进入取数时记录时刻与当时闸门占用（on_enter 要求 'static，Arc 捕获）。
        let entered: std::sync::Arc<Mutex<Option<(Instant, usize)>>> =
            std::sync::Arc::new(Mutex::new(None));
        let entered_probe = {
            let entered = std::sync::Arc::clone(&entered);
            let gate = std::sync::Arc::clone(&gate);
            move || {
                let now = Instant::now();
                let active = gate.active();
                *entered
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some((now, active));
            }
        };

        let mut hub = MediaHub::new();
        hub.add_source(
            "x",
            Box::new(
                // 第一次回瞬时错（429），退避后重试成功。
                CollectStub::new("x")
                    .scripted(vec![MediaError::Api {
                        code: 429,
                        msg: "too many requests".into(),
                    }])
                    .calls(x_calls.clone())
                    .counters(counters.clone()),
            ),
        )
        .unwrap();
        hub.add_source(
            "p",
            Box::new(
                CollectStub::new("p")
                    .delay(Duration::from_millis(80))
                    .counters(counters.clone())
                    .on_enter(entered_probe),
            ),
        )
        .unwrap();

        let started = Instant::now();
        let libs = hub
            .collect_with(&gate, |entry| entry.source.libraries(), |_, library| library)
            .unwrap();

        // x 重试成功 + p：两源都回来。
        assert_eq!(libs.len(), 2);
        assert_eq!(x_calls.load(std::sync::atomic::Ordering::SeqCst), 2);

        // 关键断言：p 在 x 的退避窗口内就进了闸门。若实现退避时不释放槽位，
        // p 只能等 x 重试完（≥ RETRY_BACKOFF）才有槽，下面的时间断言会红。
        let (p_enter, p_active) = entered
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .expect("p 应该已进入取数");
        assert_eq!(p_active, 1, "p 进入时闸门里只有 p：x 退避期间不占槽");
        assert!(
            p_enter.duration_since(started) < RETRY_BACKOFF,
            "闸门退避期间没释放：p 等了 {:?} 才进入",
            p_enter.duration_since(started)
        );
        // 峰值不超上限：x / p 从未同时取数。
        assert_eq!(
            counters.peak.load(std::sync::atomic::Ordering::SeqCst),
            1,
            "闸门上限 1 被突破"
        );
    }

    /// 瞬时 / 永久错误的分类表（口径见 [`is_transient`] 的文档表）。
    ///
    /// `Http` 变体在测试里构造不出来（reqwest::Error 无公开构造器），且当前
    /// 所有源的 reqwest 错误都经 `http_error()` 拍平成 `Other`，故表测覆盖
    /// 可构造的变体；`Http` 分支靠真服务器观察 + 代码走查。
    #[test]
    fn transient_error_classification_table() {
        let api = |code: i64, msg: &str| MediaError::Api {
            code,
            msg: msg.into(),
        };

        // —— 瞬时：限流 / 设备上限 / 连接抖动 ——
        assert!(is_transient(&api(429, "too many requests")));
        assert!(is_transient(&api(502, "bad gateway")));
        assert!(is_transient(&api(503, "service unavailable")));
        assert!(is_transient(&api(504, "gateway timeout")));
        // emby 实测：403 设备上限（服务端原文是 LOGIN_DEVICE_LIMIT，
        // 中文文案按「设备上限」标记匹配）。
        assert!(is_transient(&api(403, "LOGIN_DEVICE_LIMIT")));
        assert!(is_transient(&api(403, "登录设备已达设备上限，请稍后重试")));
        // fnos 实测：-8 并发登录限流。
        assert!(is_transient(&api(-8, "Too many request")));
        // 适配器显式可重试。
        assert!(is_transient(&MediaError::Provider {
            code: "RATE_LIMITED",
            message: "limited",
            retryable: true,
        }));
        // 拍平的 reqwest 文本：拒连 / 超时 / 连接重置。
        assert!(is_transient(&MediaError::Other(
            "http error: error sending request for url (http://127.0.0.1:9/x) <- client error (Connect) <- tcp connect error <- Connection refused (os error 61)".into()
        )));
        assert!(is_transient(&MediaError::Other(
            "http error: error sending request for url (http://a/x) <- client error (Request) <- operation timed out".into()
        )));
        assert!(is_transient(&MediaError::Other(
            "http error: error sending request for url (http://a/x) <- client error (Connect) <- Connection reset by peer (os error 54)".into()
        )));

        // —— 永久：认证 / 权限 / 不存在 / 解析 / 配置 ——
        assert!(!is_transient(&api(401, "invalid credentials")));
        // 403 不带设备上限标记 = 认证 / 权限问题。
        assert!(!is_transient(&api(403, "no permission")));
        assert!(!is_transient(&api(404, "not found")));
        assert!(!is_transient(&api(500, "internal error")));
        // 解析错误（code 0）。
        assert!(!is_transient(&api(0, "返回无法解析")));
        assert!(!is_transient(&MediaError::Provider {
            code: "AUTH_FAILED",
            message: "auth failed",
            retryable: false,
        }));
        assert!(!is_transient(&MediaError::Other("不支持的源类型：smb".into())));
        assert!(!is_transient(&MediaError::Other("文件不存在：/Volumes/x".into())));
        assert!(!is_transient(&MediaError::Json(
            serde_json::from_str::<u8>("not json").unwrap_err()
        )));
        // URL 里带 "timeout" 但最深层原因是 DNS 失败：永久（只认最深层，
        // 避开 URL 关键词误伤，同 sync::http 的教训）。
        assert!(!is_transient(&MediaError::Other(
            "http error: error sending request for url (http://timeout.example.com/x) <- client error (Connect) <- dns error <- failed to lookup address information".into()
        )));
    }

    #[test]
    fn records_ties_keep_source_order() {
        // 三个源 last_played 相同：合并后保持源顺序（稳定排序，与串行版一致）。
        let mut hub = MediaHub::new();
        for tag in ["t-a", "t-b", "t-c"] {
            hub.add_source(
                tag,
                Box::new(CollectStub::new(tag).recs(1).last_played(Some(100))),
            )
            .unwrap();
        }

        let records = hub.records().unwrap();
        let ids: Vec<&str> = records
            .iter()
            .map(|record| record.item_id.as_str())
            .collect();
        assert_eq!(ids, vec!["t-a:r0", "t-b:r0", "t-c:r0"]);
    }

    #[test]
    fn image_source_keeps_the_raw_path() {
        let image = two_sources().image_source("b:/p.webp").unwrap();
        assert_eq!(image.url, "http://b/p.webp");
    }

    #[test]
    fn image_source_resolves_bare_and_prefixed_sync_objects() {
        let hub = MediaHub::new();
        let id = "c".repeat(64);
        for path in [format!("syncobj:{id}"), format!("p115:syncobj:{id}")] {
            let image = hub.image_source(&path).unwrap();
            assert_eq!(image.object_id.as_deref(), Some(id.as_str()), "{path}");
        }
    }

    #[test]
    fn unknown_source_is_reported() {
        let hub = MediaHub::new();
        let err = hub.detail("nope:x").unwrap_err().to_string();
        assert!(err.contains("没有这个媒体源"), "{err}");
    }

    /// 第一条线路立刻拒绝连接时，要自动换到第二条并把它回报成当前线路。
    #[test]
    fn connect_many_falls_back_to_the_next_line() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;

        // 占一个端口再释放：拿它当「第一条线路」，连接会被立刻拒绝。
        let dead = {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            format!("http://{}", listener.local_addr().unwrap())
        };

        // 第二条线路：最小飞牛服务端，登录直接给 token，其余请求给一个 200。
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let live = format!("http://{}", listener.local_addr().unwrap());
        let stop = Arc::new(AtomicBool::new(false));
        let stop_server = stop.clone();
        let server = std::thread::spawn(move || {
            while !stop_server.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut socket, _)) => {
                        // BSD/macOS accept() inherits O_NONBLOCK from the listener;
                        // Linux does not. Writes need a blocking socket.
                        socket.set_nonblocking(false).unwrap();
                        socket
                            .set_read_timeout(Some(Duration::from_secs(2)))
                            .unwrap();
                        let mut buf = [0u8; 4096];
                        let _ = socket.read(&mut buf);
                        let body = r#"{"code":0,"data":{"token":"t"}}"#;
                        let reply = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\
                             Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        );
                        let _ = socket.write_all(reply.as_bytes());
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(5)),
                }
            }
        });

        let config = SourceConfig {
            id: "s1".into(),
            name: "源".into(),
            kind: "fnos".into(),
            base: dead,
            username: "u".into(),
            password: "p".into(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: vec![live.clone()],
            line_names: Default::default(),
            ..SourceConfig::default()
        };

        let results = connect_many(&[config], |_, _, _| {});
        stop.store(true, Ordering::Relaxed);
        server.join().unwrap();

        assert!(results[0].ok, "没换到第二条线路：{:?}", results[0].error);
        assert_eq!(results[0].base.as_deref(), Some(live.as_str()));
    }

    #[test]
    fn connect_reports_when_every_line_fails() {
        use std::net::TcpListener;

        // 两条线路都指向刚释放的端口：连接会被立刻拒绝，不用等超时。
        // 两个 listener 同时占着再一起释放，保证拿到的是两个不同端口。
        let first_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let second_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let first = format!("http://{}", first_listener.local_addr().unwrap());
        let second = format!("http://{}", second_listener.local_addr().unwrap());
        assert_ne!(first, second);
        drop((first_listener, second_listener));

        let config = SourceConfig {
            id: "s1".into(),
            name: "源".into(),
            kind: "fnos".into(),
            base: first,
            username: "u".into(),
            password: "p".into(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: vec![second],
            line_names: Default::default(),
            ..SourceConfig::default()
        };

        let results = connect_many(&[config], |_, _, _| {});

        assert!(!results[0].ok, "全部线路都不通，结果不该是成功");
        let error = results[0].error.clone().unwrap_or_default();
        assert!(error.contains("2 条线路都连不上"), "实际提示：{error}");
    }

    /// 只会回 401（密码错）的最小服务端：给认证类错误测试当桩。
    fn spawn_auth_401_server() -> (
        String,
        std::sync::Arc<std::sync::atomic::AtomicBool>,
        std::thread::JoinHandle<()>,
    ) {
        use std::io::{Read, Write};
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;

        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let stop = Arc::new(AtomicBool::new(false));
        let stop_server = stop.clone();
        let server = std::thread::spawn(move || {
            while !stop_server.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut socket, _)) => {
                        socket.set_nonblocking(false).unwrap();
                        socket
                            .set_read_timeout(Some(Duration::from_secs(2)))
                            .unwrap();
                        let mut buf = [0u8; 4096];
                        let _ = socket.read(&mut buf);
                        let body = r#"{"Message":"Invalid username or password"}"#;
                        let reply = format!(
                            "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\n\
                             Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        );
                        let _ = socket.write_all(reply.as_bytes());
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(5)),
                }
            }
        });
        (url, stop, server)
    }

    /// 认证失败 + 连接失败混合：两类都报，认证文案不被「连不上」吞掉。
    #[test]
    fn connect_mixed_auth_and_network_error_reports_both() {
        use std::net::TcpListener;

        let (auth_line, stop, server) = spawn_auth_401_server();

        // 第二条线路：刚释放的端口，连接立刻拒绝。
        let dead = {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            format!("http://{}", listener.local_addr().unwrap())
        };

        let config = SourceConfig {
            id: "s1".into(),
            name: "源".into(),
            kind: "emby".into(),
            base: auth_line,
            username: "u".into(),
            password: "p".into(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: vec![dead],
            line_names: Default::default(),
            ..SourceConfig::default()
        };

        let results = connect_many(&[config], |_, _, _| {});
        stop.store(true, std::sync::atomic::Ordering::Relaxed);
        server.join().unwrap();

        assert!(!results[0].ok);
        let error = results[0].error.clone().unwrap_or_default();
        assert!(error.contains("1 条认证失败"), "实际提示：{error}");
        assert!(error.contains("1 条连接失败"), "实际提示：{error}");
        assert!(
            error.contains("Invalid username or password") || error.contains("401"),
            "认证文案必须保留：{error}"
        );
        assert!(
            !error.contains("都连不上"),
            "混合失败不该一律说连不上：{error}"
        );
    }

    /// 全部线路都是认证失败：说「都登录失败」，不说「连不上」。
    #[test]
    fn connect_all_auth_errors_says_login_failed() {
        // 两个独立的 401 桩：同一 URL 会被线路去重，凑不出两条候选。
        let (auth_line, stop, server) = spawn_auth_401_server();
        let (auth_line_2, stop_2, server_2) = spawn_auth_401_server();

        let config = SourceConfig {
            id: "s1".into(),
            name: "源".into(),
            kind: "emby".into(),
            base: auth_line,
            username: "u".into(),
            password: "p".into(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: vec![auth_line_2],
            line_names: Default::default(),
            ..SourceConfig::default()
        };

        let results = connect_many(&[config], |_, _, _| {});
        stop.store(true, std::sync::atomic::Ordering::Relaxed);
        stop_2.store(true, std::sync::atomic::Ordering::Relaxed);
        server.join().unwrap();
        server_2.join().unwrap();

        let error = results[0].error.clone().unwrap_or_default();
        assert!(error.contains("2 条线路都登录失败"), "实际提示：{error}");
        assert!(!error.contains("都连不上"), "实际提示：{error}");
    }

    /// 单线路认证失败：原文原样上报，不加线路数前缀。
    #[test]
    fn connect_single_auth_error_has_no_line_prefix() {
        let (auth_line, stop, server) = spawn_auth_401_server();

        let config = SourceConfig {
            id: "s1".into(),
            name: "源".into(),
            kind: "emby".into(),
            base: auth_line,
            username: "u".into(),
            password: "p".into(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: Vec::new(),
            line_names: Default::default(),
            ..SourceConfig::default()
        };

        let results = connect_many(&[config], |_, _, _| {});
        stop.store(true, std::sync::atomic::Ordering::Relaxed);
        server.join().unwrap();

        let error = results[0].error.clone().unwrap_or_default();
        assert!(
            error.contains("Invalid username or password") || error.contains("401"),
            "认证文案必须保留：{error}"
        );
        assert!(!error.contains("条线路"), "单线路不该带线路数前缀：{error}");
    }

    /// 登录响应按用户名延时的桩服务：`uN` 的登录请求延时 N × `step`，其它请求立即回。
    ///
    /// 给 [`connect_many`] 做并发口径用：延时由源的用户名决定，多个源同时登录
    /// 时各延各的、互不排队（每个连接一个线程），墙钟时间就能区分「并发」与「串行」。
    fn spawn_delayed_login_server(
        step: Duration,
    ) -> (
        String,
        std::sync::Arc<std::sync::atomic::AtomicBool>,
        std::thread::JoinHandle<()>,
    ) {
        use std::io::{Read, Write};
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::Arc;

        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let stop = Arc::new(AtomicBool::new(false));
        let stop_server = stop.clone();
        let server = std::thread::spawn(move || {
            while !stop_server.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((mut socket, _)) => {
                        // 每个连接一个线程：多源并发登录时各自的延时互不阻塞。
                        std::thread::spawn(move || {
                            socket.set_nonblocking(false).unwrap();
                            socket
                                .set_read_timeout(Some(Duration::from_secs(5)))
                                .unwrap();
                            // 收完头部 + Content-Length 声明的正文。
                            let mut buf: Vec<u8> = Vec::new();
                            let mut chunk = [0u8; 1024];
                            let mut need: Option<usize> = None;
                            loop {
                                let read = match socket.read(&mut chunk) {
                                    Ok(0) | Err(_) => break,
                                    Ok(n) => n,
                                };
                                buf.extend_from_slice(&chunk[..read]);
                                if need.is_none() {
                                    if let Some(pos) =
                                        buf.windows(4).position(|w| w == b"\r\n\r\n")
                                    {
                                        let head = String::from_utf8_lossy(&buf[..pos])
                                            .to_ascii_lowercase();
                                        let len = head
                                            .lines()
                                            .find_map(|line| {
                                                line.strip_prefix("content-length:")
                                            })
                                            .and_then(|v| v.trim().parse::<usize>().ok())
                                            .unwrap_or(0);
                                        need = Some(pos + 4 + len);
                                    }
                                }
                                if buf.len() >= need.unwrap_or(usize::MAX) {
                                    break;
                                }
                            }
                            let text = String::from_utf8_lossy(&buf).into_owned();
                            // 只有登录（POST）才延时；延迟探测的 GET 立即回，
                            // 免得把「建连并发」的口径污染成「探测并发」。
                            let delay = if text.starts_with("POST") {
                                let n = text
                                    .find("\"username\":\"u")
                                    .and_then(|p| text.as_bytes().get(p + 13).copied())
                                    .map(|b| b.saturating_sub(b'0') as u32)
                                    .unwrap_or(0);
                                step * n
                            } else {
                                Duration::ZERO
                            };
                            if !delay.is_zero() {
                                std::thread::sleep(delay);
                            }
                            let body = r#"{"code":0,"data":{"token":"t"}}"#;
                            let reply = format!(
                                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\
                                 Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
                                body.len()
                            );
                            let _ = socket.write_all(reply.as_bytes());
                            let _ = socket.flush();
                        });
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(5)),
                }
            }
        });
        (url, stop, server)
    }

    /// 并发建连必须真并行、回调必须逐源流式：4 个源登录分别延时 0 / 300 / 600 / 900ms。
    ///
    /// 串行的话整轮至少 0+300+600+900 = 1.8s；并发的话整轮约等于最慢的一档
    /// （~0.9s），且最快源的回调远早于最慢源登录完成就要到达——界面靠这个
    /// 逐条点亮卡片，谁连完谁先显示，不等最慢的。
    #[test]
    fn connect_many_logs_in_parallel() {
        use std::sync::Mutex;

        let (url, stop, server) = spawn_delayed_login_server(Duration::from_millis(300));

        let configs: Vec<SourceConfig> = (0..4)
            .map(|i| SourceConfig {
                id: format!("s{i}"),
                name: format!("源{i}"),
                kind: "fnos".into(),
                base: url.clone(),
                username: format!("u{i}"),
                password: "p".into(),
                data_dir: String::new(),
                paths: Vec::new(),
                proxy: String::new(),
                online_scrape: false,
                lines: Vec::new(),
                line_names: Default::default(),
                ..SourceConfig::default()
            })
            .collect();

        let started = Instant::now();
        let callback_at = Mutex::new(Vec::<(String, Duration)>::new());
        let results = connect_many(&configs, |_config, result, info| {
            if result.is_ok() {
                callback_at
                    .lock()
                    .unwrap()
                    .push((info.id.clone(), started.elapsed()));
            }
        });
        let elapsed = started.elapsed();
        stop.store(true, std::sync::atomic::Ordering::Relaxed);
        server.join().unwrap();

        assert!(
            results.iter().all(|r| r.ok),
            "有源没连上：{:?}",
            results.iter().map(|r| (&r.id, &r.ok, &r.error)).collect::<Vec<_>>()
        );
        // 并发口径用「各源登录耗时之和 vs 整轮墙钟」判断，不依赖机器绝对速度：
        // 延时设计 0/300/600/900ms，串行时两者约等于 1:1；并发时各源重叠，
        // 之和应明显超过墙钟（这里要求至少多出 30%）。
        let total_ms: u64 = results.iter().map(|r| r.ms).sum();
        eprintln!(
            "connect_many 并发口径：整轮 {elapsed:?}，各源耗时之和 {total_ms}ms（串行应 ≈ 1:1）"
        );
        assert!(
            u128::from(total_ms) * 10 > elapsed.as_millis() * 13,
            "建连没有重叠（疑似串行）：各源耗时之和 {total_ms}ms，整轮 {:?}",
            elapsed
        );
        let calls = callback_at.lock().unwrap();
        assert_eq!(calls.len(), 4, "每个源都应回调一次：{calls:?}");
        let first = calls.iter().min_by_key(|(_, at)| *at).expect("没有回调");
        assert_eq!(first.0, "s0", "最先回调的应是无延时的源：{calls:?}");
        // 流式语义：快源的回调必须早于慢源登录完成（慢源自己的耗时），
        // 而不是整轮结束才一起到——界面靠这个逐条点亮卡片。
        let slowest_ms = results.iter().map(|r| r.ms).max().unwrap_or(0);
        assert!(
            first.1.as_millis() < u128::from(slowest_ms),
            "快源的回调被慢源拖住了：{:?}，最慢源耗时 {slowest_ms}ms",
            calls
        );
    }
}
