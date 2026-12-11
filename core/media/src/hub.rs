//! 聚合层：把多个媒体源合并成「一个界面」。
//!
//! 为什么要放在核心里：Android / TV / macOS 也要同样的合并规则，写在 UI 里等于
//! 每个端抄一遍（ARCHITECTURE §1.2）。
//!
//! 身份规则：对外所有 id 都是 `<sourceId>:<rawId>`，图片路径同理
//! （`<sourceId>:/4e/05/poster.webp`）。适配器内部只认自己的裸 id，
//! 进出聚合层时统一加/去前缀，界面拿到的 id 始终可以跨源唯一定位。

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde::Serialize;

use crate::error::{MediaError, Result};
use crate::models::{
    Person,
    MediaInfo,
    Genre, ImageSource, ItemSource, ListQuery, MediaDetail, MediaItem, MediaKind, MediaLibrary,
    Paged, PlayRecord, PlaySource, SearchResult, SourceFailure,
};
use crate::sources::{create, MediaSource, SourceConfig};

/// 分隔符：源的 id 来自配置（guid / uuid），不会含冒号。
const SEP: char = ':';

pub struct MediaHub {
    entries: Vec<Entry>,
    /// 详情短缓存：详情页的「资源」区会再要一次 detail，直接复用。
    /// 收藏 / 标记看完时清掉，其余字段（简介、季集数）基本不变。
    details: Mutex<HashMap<String, (Instant, MediaDetail)>>,
    /// 媒体信息长缓存：轨道清单不会变，重进同一部片不用再问服务器。
    infos: Mutex<HashMap<String, (Instant, MediaInfo)>>,
    /// 搜索结果短缓存：详情页「资源」每次都要按标题搜一遍（飞牛约 1 秒）。
    searches: Mutex<HashMap<String, (Instant, SearchResult)>>,
}

const DETAIL_TTL: Duration = Duration::from_secs(60);
const INFO_TTL: Duration = Duration::from_secs(30 * 60);
const SEARCH_TTL: Duration = Duration::from_secs(2 * 60);
/// 缓存条目上限：逛一晚上也不该一直涨。
const CACHE_LIMIT: usize = 64;

struct Entry {
    id: String,
    source: Box<dyn MediaSource>,
}

/// 并行建连的一个结果。界面用它显示每个源连没连上、花了多久。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceConnect {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub ok: bool,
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
    let mut success: Option<(SourceConfig, Box<dyn MediaSource>)> = None;

    for base in &bases {
        let mut attempt = config.clone();
        attempt.base = base.clone();
        match create(&attempt) {
            Some(mut source) => match source.login() {
                Ok(()) => {
                    success = Some((attempt, source));
                    break;
                }
                Err(err) => last_error = Some(err.to_string()),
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
            let error = match (bases.len(), last_error) {
                (n, Some(err)) if n > 1 => format!("{n} 条线路都连不上：{err}"),
                (_, Some(err)) => err,
                _ => "没有可用的线路地址".to_string(),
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

/// 合并前先记下是哪个源给的库，重名时要用源名区分。
struct QualifiedLibrary {
    entry_id: String,
    source_name: String,
    library: MediaLibrary,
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
            details: Mutex::new(HashMap::new()),
            infos: Mutex::new(HashMap::new()),
            searches: Mutex::new(HashMap::new()),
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
        if map.len() >= CACHE_LIMIT {
            map.clear();
        }
        map.insert(id.to_string(), (Instant::now(), detail.clone()));
    }

    /// 收藏 / 标记看完之后详情会变：只清这一条。
    fn invalidate_detail(&self, id: &str) {
        if let Ok(mut map) = self.details.lock() {
            map.remove(id);
        }
    }

    /// 播放回写（进度 / 播完）之后详情会变：续播点、已观看、下一集都可能改。
    /// 回写的是**集**的 id、详情缓存的是**剧**的 id，对不上，所以整批清掉；
    /// 详情本身只要几毫秒，下次进详情重取即可。
    fn invalidate_all_details(&self) {
        if let Ok(mut map) = self.details.lock() {
            map.clear();
        }
    }

    /// 进度 / 已观看变了，搜索结果里的 `progress` / `watched` 也一起过期。
    /// `item_sources` 的当前源进度优先取搜索缓存，不清就会在「资源」卡上
    /// 停留旧进度，直到两分钟 TTL 到期。
    fn invalidate_searches(&self) {
        if let Ok(mut map) = self.searches.lock() {
            map.clear();
        }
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

    /// 同 id 的源替换旧的，而不是再挂一份。
    ///
    /// 改配置、重连、加第二个源之后重新 `addMany`，同一个源都会被再交一次；
    /// 如果直接 push，`libraries()` 就会返回重复的库 id，界面列表的 key 直接撞车。
    fn replace_entry(&mut self, id: &str, source: Box<dyn MediaSource>) {
        if let Some(slot) = self.entries.iter_mut().find(|e| e.id == id) {
            slot.source = source;
        } else {
            self.entries.push(Entry {
                id: id.to_string(),
                source,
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
    ///
    /// 两个源都叫「影视」时，标题后追加源名，否则界面上分不清按下的是哪个。
    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        let mut list = self.collect(
            |entry| entry.source.libraries(),
            |entry, library| QualifiedLibrary {
                entry_id: entry.id.clone(),
                source_name: entry.source.name().to_string(),
                library,
            },
        )?;

        let mut counts: HashMap<String, usize> = HashMap::new();
        for item in &list {
            *counts.entry(item.library.title.clone()).or_default() += 1;
        }

        Ok(list
            .drain(..)
            .map(|QualifiedLibrary { entry_id, source_name, mut library }| {
                let title = library.title.clone();
                if counts.get(&title).copied().unwrap_or(0) > 1 {
                    library.title = format!("{title} · {source_name}");
                }

                library.id = qualify(&entry_id, &library.id);
                // 聚合层的「源」是入口 id，与设置页的 Connections 对齐。
                library.source_id = entry_id;
                library.poster_path = qualify_opt(&library.source_id, library.poster_path.take());
                library
            })
            .collect())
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

    /// 跨源关键词搜索：各源并发，按「标题 + 年份 + 类型（剧再比集数）」去重，
    /// 同一部片只留一条，其余来源挂在 `sources` 里供界面切换。
    ///
    /// 选主源：有进度 > 用户设的源顺序（`entries` 顺序）> 分辨率。
    /// 某个源失败只进 `failed`，不影响其它源；全失败才返回错误。
    pub fn search(&self, query: &str) -> Result<SearchResult> {
        let key = query.trim().to_lowercase();
        if !key.is_empty() {
            if let Ok(mut map) = self.searches.lock() {
                match map.get(&key) {
                    Some((at, value)) if at.elapsed() < SEARCH_TTL => {
                        return Ok(value.clone());
                    }
                    Some(_) => {
                        map.remove(&key);
                    }
                    None => {}
                }
            }
        }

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

        let results = std::thread::scope(|scope| {
            let handles: Vec<_> = self
                .entries
                .iter()
                .map(|entry| scope.spawn(move || entry.source.search(query)))
                .collect();

            handles
                .into_iter()
                .map(|handle| handle.join())
                .collect::<Vec<_>>()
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

        let result = SearchResult { items, failed };
        // 有源失败时不缓存：源抖一下不该让详情「资源」少一行整整两分钟。
        if !key.is_empty() && result.failed.is_empty() {
            if let Ok(mut map) = self.searches.lock() {
                if map.len() >= CACHE_LIMIT {
                    map.clear();
                }
                map.insert(key, (Instant::now(), result.clone()));
            }
        }

        Ok(result)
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

    pub fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        if let Some(hit) = self.cached_detail(item_id) {
            return Ok(hit);
        }

        let (entry, raw) = self.route(item_id)?;
        let mut detail = entry.source.detail(raw)?;

        detail.id = qualify(&entry.id, &detail.id);
        detail.poster_path = qualify_opt(&entry.id, detail.poster_path);
        detail.backdrop_path = qualify_opt(&entry.id, detail.backdrop_path);
        detail.logo_path = qualify_opt(&entry.id, detail.logo_path);
        detail.play_item_id = qualify_opt(&entry.id, detail.play_item_id);
        detail.parent_id = qualify_opt(&entry.id, detail.parent_id);
        detail.single_child_id = qualify_opt(&entry.id, detail.single_child_id);

        self.store_detail(item_id, &detail);
        Ok(detail)
    }

    /// 详情页「资源」列表：同一部片在所有源里的条目。
    ///
    /// 从搜索页之外的入口（媒体库、记录、播放页下一集）进详情时，界面手里只有
    /// 一个条目 id；这里用详情标题各源再搜一遍，按搜索去重的同一套规则归组，
    /// 把同一部片的其它源找出来。排序同搜索：有进度 > 源顺序 > 分辨率。
    pub fn item_sources(&self, item_id: &str) -> Result<Vec<ItemSource>> {
        let (entry, raw) = self.route(item_id)?;
        // 详情页刚取过一次：走短缓存，不再问服务器（id 已是带前缀的）。
        let detail = self.detail(item_id)?;

        // 单集 / 单季不进「资源」：那是一部剧内部的层级，不是同一部片的另一个源。
        if matches!(detail.kind, MediaKind::Episode | MediaKind::Season) {
            return Ok(Vec::new());
        }

        // 只连了一个源：没有「同一部片的另一个源」，不用按标题搜一遍
        // （飞牛一次约 1 秒）。但这一行仍要列出来——用户要一眼看到这部片
        // 在哪个库（两端 UI 都按「单源也显示」写的）。进度用播放源现算：
        // 飞牛和详情页共用 10 秒缓存，这里通常直接命中。
        if self.entries.len() <= 1 {
            // 已看完的条目：飞牛标已看后会把续播点 ts 清零，live_progress 会算成 0，
            // 但这一行要按 is_watched 显示成看完——详情页顶部按钮也读 is_watched，
            // 不然「资源」卡显示「未看」、顶部却显示「标记为未观看」，自相矛盾。
            let progress = if detail.is_watched == Some(true) {
                1.0
            } else {
                live_progress(entry.source.as_ref(), raw).unwrap_or(0.0)
            };
            return Ok(vec![ItemSource {
                item_id: detail.id.clone(),
                source_id: entry.id.clone(),
                source_name: entry.source.name().to_string(),
                resolution: detail.resolution.clone(),
                progress,
            }]);
        }

        let key = GroupKey {
            title: crate::text::normalize_key(&detail.title),
            year: detail
                .release_date
                .as_deref()
                .and_then(crate::text::year_of),
            kind: group_kind(detail.kind),
            episodes: detail.episode_count.or(detail.local_episode_count),
        };

        let mut rows: Vec<(usize, ItemSource)> = Vec::new();

        // 先放各源搜到的那一条（带真实进度）。一个源只留一条：搜索里已经把
        // 同源的剧 / 季合并了，这里再按 source_id 兜一层，资源列表不会出现
        // 同一个服务器两次。
        if let Ok(found) = self.search(&detail.title) {
            for item in found.items {
                if !key.matches(&GroupKey::of(&item)) {
                    continue;
                }
                for source in item.sources {
                    if rows.iter().any(|(_, row)| row.source_id == source.source_id) {
                        continue;
                    }
                    let priority = self
                        .entries
                        .iter()
                        .position(|e| e.id == source.source_id)
                        .unwrap_or(usize::MAX);
                    rows.push((priority, source));
                }
            }
        }

        // 当前详情所在的源用详情自己的 id：同一部剧的季 / 另一条重复条目
        // 不能顶掉用户正在看的这一条。
        let own_id = detail.id.clone();
        let own_progress = rows
            .iter()
            .find(|(_, row)| row.item_id == own_id)
            .map(|(_, row)| row.progress)
            .unwrap_or(0.0);
        rows.retain(|(_, row)| row.source_id != entry.id);

        // 搜索里的进度按「列表接口给的片长」算；飞牛的短剧 / 没刮削的条目
        // 在那里片长是 0，于是进度恒为 0——单源分支却是用播放源现算的，
        // 两条分支的口径必须一致，否则同一个源在一源 / 多源时显示「看过 4%」
        // 和「未看」两种结果。搜索说没看过时，再用播放源核一次。
        // 已看完的同单源分支：以 is_watched 为准，别被清零的 ts 骗成「未看」。
        let own_progress = if detail.is_watched == Some(true) {
            1.0
        } else if own_progress > 0.0 {
            own_progress
        } else {
            live_progress(entry.source.as_ref(), raw).unwrap_or(0.0)
        };

        let priority = self
            .entries
            .iter()
            .position(|e| e.id == entry.id)
            .unwrap_or(0);
        rows.push((
            priority,
            ItemSource {
                item_id: own_id,
                source_id: entry.id.clone(),
                source_name: entry.source.name().to_string(),
                resolution: detail.resolution.clone(),
                progress: own_progress,
            },
        ));

        rows.sort_by(|a, b| {
            let a_watched = a.1.progress > 0.0;
            let b_watched = b.1.progress > 0.0;
            b_watched
                .cmp(&a_watched)
                .then(a.0.cmp(&b.0))
                .then(resolution_rank(&b.1.resolution).cmp(&resolution_rank(&a.1.resolution)))
        });

        Ok(rows.into_iter().map(|(_, row)| row).collect())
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
            self.invalidate_all_details();
            self.invalidate_searches();
        }
        result
    }

    /// 播放结束 / 关窗：给服务端一次「停了」的信号（Emby 靠它落 UserData）。
    pub fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        let result = entry.source.report_stopped(raw, position, duration);
        if result.is_ok() {
            self.invalidate_all_details();
            self.invalidate_searches();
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
            self.invalidate_searches();
        }
        result
    }

    /// 移除观看记录。
    pub fn remove_play_record(&self, item_id: &str) -> Result<()> {
        let (entry, raw) = self.route(item_id)?;
        entry.source.remove_play_record(raw)
    }

    /// 合并所有源的收藏列表。
    pub fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        let mut items = Vec::new();
        let mut total = 0i64;
        let mut last_error = None;

        for entry in &self.entries {
            match entry.source.favorites(page, page_size) {
                Ok(paged) => {
                    total += paged.total;
                    let mut list = paged.items;
                    qualify_items(&entry.id, &mut list);
                    items.extend(list);
                }
                Err(err) => last_error = Some(err),
            }
        }

        if items.is_empty() {
            if let Some(err) = last_error {
                return Err(err);
            }
        }

        Ok(Paged {
            items,
            total,
            page,
            page_size,
        })
    }

    /// 合并所有源的播放记录，按最近播放倒序。
    pub fn records(&self) -> Result<Vec<PlayRecord>> {
        let mut merged = self.collect(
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
        let (entry, raw) = self.route(path)?;
        entry.source.image_source(raw)
    }

    /// 带显示宽度的图片地址：飞牛走 `?w=`，Emby / Jellyfin 走 `maxWidth`。
    pub fn image_source_sized(&self, path: &str, width: u32) -> Result<ImageSource> {
        let (entry, raw) = self.route(path)?;
        entry.source.image_source_sized(raw, width)
    }

    // —— 内部 ——

    fn route<'a>(&'a self, qualified: &'a str) -> Result<(&'a Entry, &'a str)> {
        let (source_id, raw) = split(qualified)?;
        let entry = self
            .entries
            .iter()
            .find(|e| e.id == source_id)
            .ok_or_else(|| MediaError::Other(format!("没有这个媒体源：{source_id}")))?;

        Ok((entry, raw))
    }

    /// 对每个源跑一次，把结果按 `map` 转成对外形状；跳过失败的源。
    fn collect<T, U, F, M>(&self, fetch: F, map: M) -> Result<Vec<U>>
    where
        F: Fn(&Entry) -> Result<Vec<T>>,
        M: Fn(&Entry, T) -> U,
    {
        let mut out = Vec::new();
        let mut last_error = None;

        for entry in &self.entries {
            match fetch(entry) {
                Ok(list) => out.extend(list.into_iter().map(|item| map(entry, item))),
                Err(err) => last_error = Some(err),
            }
        }

        if out.is_empty() {
            if let Some(err) = last_error {
                return Err(err);
            }
        }

        Ok(out)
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
        item.parent_id = qualify_opt(source_id, item.parent_id.take());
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

/// 去重键：标题归一 + 年份 + 类型 + 剧集数。
struct GroupKey {
    title: String,
    year: Option<i32>,
    kind: MediaKind,
    episodes: Option<i32>,
}

impl GroupKey {
    fn of(item: &MediaItem) -> Self {
        Self {
            title: crate::text::normalize_key(&item.title),
            year: item.year,
            kind: group_kind(item.kind),
            episodes: item.episode_count.or(item.local_episode_count),
        }
    }

    /// 年份 / 集数只有两边都给了且不同才算不同片；缺一边就按同一部合并。
    fn matches(&self, other: &Self) -> bool {
        self.title == other.title
            && self.kind == other.kind
            && compatible(self.year, other.year)
            && compatible(self.episodes, other.episodes)
    }

    /// 作为「组键」比较时用：缺的一边先用候选补齐，再判断。
    /// 以前年份缺失等于永远匹配，先到的无年份条目会把同名的不同年份电影全吞进来；
    /// 补齐后，后面遇到明确不同年份的片子会新开一组。
    ///
    /// 判完才写回：`position(|g| g.key.absorb(&key))` 会对沿途每个分组都试一遍，
    /// 失败也把候选的年份/集数留在组键上，后面本该合并的条目就会新开一组（结果重复）。
    fn absorb(&mut self, other: &Self) -> bool {
        if self.title != other.title || self.kind != other.kind {
            return false;
        }

        let year = if self.year.is_none() { other.year } else { self.year };
        if !compatible(year, other.year) {
            return false;
        }

        let episodes = if self.episodes.is_none() {
            other.episodes
        } else {
            self.episodes
        };
        if !compatible(episodes, other.episodes) {
            return false;
        }

        self.year = year;
        self.episodes = episodes;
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

/// 电影 / 视频文件 / 未知都算「电影」；剧 / 季 / 集都算「剧」。
/// 不同源对同一部片的叫法不一样（Emby 给 Movie，本地文件给 Video），不归一就合不起来。
fn group_kind(kind: MediaKind) -> MediaKind {
    match kind {
        MediaKind::Movie | MediaKind::Video | MediaKind::Unknown => MediaKind::Movie,
        MediaKind::Series | MediaKind::Season | MediaKind::Episode => MediaKind::Series,
        other => other,
    }
}

/// 命中一集时按父级展示成一部剧（搜索页不该出现同一部剧的十几集）。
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
        MediaKind::Series | MediaKind::Movie => 3,
        MediaKind::Season => 2,
        MediaKind::Episode | MediaKind::Video => 1,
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
        // 同一个源可能把同一部片给了多次：飞牛的搜索会同时返回剧和它的季
        // （两条 id 不同，标题 / 年份 / 集数都一样）。一个源只能算一个来源，
        // 否则界面会显示「2 源」，资源列表里同一个服务器出现两次。
        if let Some(existing) = self
            .candidates
            .iter_mut()
            .find(|existing| existing.source_id == candidate.source_id)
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
        MediaKind::Movie | MediaKind::Series | MediaKind::Episode | MediaKind::Video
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
            Paged { items, total: self.total, page, page_size }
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

    fn key(title: &str, year: Option<i32>, episodes: Option<i32>) -> GroupKey {
        GroupKey {
            title: crate::text::normalize_key(title),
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
        let detail_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let search_calls = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let mock = Mock {
            tag,
            hits,
            fail_search,
            is_watched: None,
            play_position: 30,
            detail_calls: detail_calls.clone(),
            search_calls: search_calls.clone(),
            info_calls: Default::default(),
        };
        (Box::new(mock), detail_calls, search_calls)
    }

    impl MediaSource for Mock {
        fn kind(&self) -> &'static str {
            "mock"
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
                episode_count: hit.and_then(|hit| hit.episode_count),
                local_episode_count: hit.and_then(|hit| hit.local_episode_count),
                resolution: hit.and_then(|hit| hit.resolution.clone()),
                original_title: None,
                overview: None,
                poster_path: Some("/p.webp".into()),
                backdrop_path: Some("/b.webp".into()),
                logo_path: None,
                rating: None,
                release_date: None,
                runtime_seconds: None,
                season_count: None,
                local_season_count: None,
                status: None,
                audio_type: None,
                color_range: None,
                play_item_id: Some("3".into()),
                single_child_id: None,
                parent_id: None,
                is_favorite: None,
                is_watched: self.is_watched,
                tmdb_id: None,
                imdb_id: None,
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

        fn set_watched(&self, _item_id: &str, _watched: bool) -> Result<()> {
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
            })
        }

        fn image_source(&self, path: &str) -> Result<ImageSource> {
            Ok(ImageSource {
                url: format!("http://{}{path}", self.tag),
                headers: Vec::new(),
                proxy: String::new(),
            })
        }
    }

    impl Mock {
        fn item(&self, id: &str, parent: &str) -> MediaItem {
            MediaItem {
                id: id.to_string(),
                title: format!("{}-{id}", self.tag),
                kind: crate::models::MediaKind::Video,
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

        // 季先到也一样：同一个源只能留一条，而且留剧而不是季。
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
    fn duplicate_library_titles_get_the_source_name() {
        // 两个源都叫「影视」，标题必须能区分，否则胶囊按错了都不知道。
        let libs = two_sources().libraries().unwrap();
        assert_eq!(libs[0].title, "影视 · a");
        assert_eq!(libs[1].title, "影视 · b");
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

    #[test]
    fn image_source_keeps_the_raw_path() {
        let image = two_sources().image_source("b:/p.webp").unwrap();
        assert_eq!(image.url, "http://b/p.webp");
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
}
