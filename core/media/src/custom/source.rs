//! 自定义源 `MediaSource` 实现与实例生命周期。

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, Instant};

use zeroize::Zeroizing;

use crate::custom::codec;
use crate::custom::crypto;
use crate::custom::dvplayer::{self, DvPlayerAdapter};
use crate::custom::js::{self, JsInstance};
use crate::custom::net;
use crate::custom::session::{self, MediaProxy};
use crate::custom::store::{
    self, AssetManifest, InstanceState, ItemMeta, ProgressEntry,
};
use crate::custom::tvbox::TvBoxAdapter;
use crate::error::{MediaError, Result};
use crate::models::{
    FilterDefinition, Genre, HomeFeed, ImageSource, ListQuery, LiveProgramme, MediaDetail, MediaItem,
    MediaKind, MediaLibrary, Paged, PlayRecord, PlaySource,
};
use crate::sources::{MediaSource, SourceConfig};

/// 已解锁加密源在进程内的临时密钥（不落盘；重启后重新锁定）。
static UNLOCKED: Mutex<BTreeMap<String, String>> = Mutex::new(BTreeMap::new());

#[cfg(test)]
pub(crate) static TEST_LOOPBACK: AtomicBool = AtomicBool::new(false);

pub fn register_unlocked_key(asset_id: &str, key_b64: &str) {
    let mut guard = UNLOCKED.lock().unwrap_or_else(|p| p.into_inner());
    guard.insert(store::safe_name(asset_id), key_b64.to_string());
}

pub fn forget_unlocked_key(asset_id: &str) {
    let mut guard = UNLOCKED.lock().unwrap_or_else(|p| p.into_inner());
    guard.remove(&store::safe_name(asset_id));
}

fn unlocked_key(asset_id: &str) -> Option<Zeroizing<String>> {
    let guard = UNLOCKED.lock().unwrap_or_else(|p| p.into_inner());
    guard.get(&store::safe_name(asset_id)).map(|key| Zeroizing::new(key.clone()))
}

/// 普通配置里的 `credential` 只由平台从安全存储注入；核心不写回普通配置。
pub(crate) fn key_from_config(config: &SourceConfig) -> Option<Zeroizing<String>> {
    let text = config.credential.trim();
    if text.is_empty() {
        return None;
    }
    if let Ok(value) = serde_json::from_str::<serde_json::Value>(text) {
        if let Some(key) = value.get("importKey").and_then(|v| v.as_str()) {
            let key = key.trim();
            return (!key.is_empty()).then(|| Zeroizing::new(key.to_string()));
        }
    }
    Some(Zeroizing::new(text.to_string()))
}

/// 协议方法未实现时按“没有这个能力”处理；其它错误原样暴露，不伪装成空结果。
fn unsupported_as_none<T>(result: Result<T>) -> Result<Option<T>> {
    match result {
        Ok(value) => Ok(Some(value)),
        Err(MediaError::Custom { code, .. }) if code == "UNSUPPORTED" => Ok(None),
        Err(err) => Err(err),
    }
}

enum Engine {
    DvPlayer(Arc<DvPlayerAdapter>),
    TvBox(Arc<TvBoxAdapter>),
}

impl Engine {
    fn clone_handle(&self) -> Engine {
        match self {
            Engine::DvPlayer(adapter) => Engine::DvPlayer(adapter.clone()),
            Engine::TvBox(adapter) => Engine::TvBox(adapter.clone()),
        }
    }
}

/// 进程内在用实例的引擎登记。删除实例前要把本进程的脚本线程关掉：DVPlayer
/// 格式源的 JS 缓存（实例目录里的 cache.sqlite 及 WAL 附属文件）由脚本线程
/// 常驻持有，Windows 上句柄不关 remove_dir_all 会因文件被占用失败。
/// 只存 Weak：实例随 hub 重建被替换或释放后登记自然失效，不阻止回收。
struct InstanceRegistration {
    engine: Weak<Mutex<Option<Engine>>>,
    sessions: Weak<Mutex<BTreeMap<String, MediaProxy>>>,
}

static LIVE_INSTANCES: Mutex<BTreeMap<(String, String), Vec<InstanceRegistration>>> =
    Mutex::new(BTreeMap::new());

fn register_live_instance(
    data_dir: &str,
    instance_id: &str,
    engine: &Arc<Mutex<Option<Engine>>>,
    sessions: &Arc<Mutex<BTreeMap<String, MediaProxy>>>,
) {
    let mut live = LIVE_INSTANCES.lock().unwrap_or_else(|p| p.into_inner());
    let entries = live.entry(store::instance_key(data_dir, instance_id)).or_default();
    entries.retain(|r| r.engine.strong_count() > 0 || r.sessions.strong_count() > 0);
    entries.push(InstanceRegistration {
        engine: Arc::downgrade(engine),
        sessions: Arc::downgrade(sessions),
    });
}

/// 关掉本进程内该实例的在用引擎与媒体会话：脚本线程随之退出，它占着的实例
/// 目录文件（SQLite 缓存）才释放。返回是否有关到东西。其它进程的占用关不掉，
/// 由删除侧的重试与提示兜底。
pub fn shutdown_instance(data_dir: &str, instance_id: &str) -> bool {
    let registrations: Vec<InstanceRegistration> = {
        let mut live = LIVE_INSTANCES.lock().unwrap_or_else(|p| p.into_inner());
        let Some(entries) = live.get_mut(&store::instance_key(data_dir, instance_id)) else {
            return false;
        };
        entries.retain(|r| r.engine.strong_count() > 0 || r.sessions.strong_count() > 0);
        if entries.is_empty() {
            live.remove(&store::instance_key(data_dir, instance_id));
            return false;
        }
        std::mem::take(entries)
    };
    let mut shut = false;
    for reg in registrations {
        // 先取走再释放：避免在锁内做析构，也不让并发调用拿到半个引擎。
        if let Some(engine) = reg.engine.upgrade() {
            let mut guard = engine.lock().unwrap_or_else(|p| p.into_inner());
            if guard.take().is_some() {
                shut = true;
            }
        }
        if let Some(sessions) = reg.sessions.upgrade() {
            let mut guard = sessions.lock().unwrap_or_else(|p| p.into_inner());
            if !guard.is_empty() {
                guard.clear();
                shut = true;
            }
        }
    }
    shut
}

pub struct CustomSource {
    id: String,
    name: String,
    data_dir: String,
    asset_id: String,
    proxy: String,
    manifest: Mutex<Option<AssetManifest>>,
    state: Arc<Mutex<InstanceState>>,
    /// Arc 包裹以便删除实例时能从进程内登记表拿到同一个槽位置空。
    engine: Arc<Mutex<Option<Engine>>>,
    sessions: Arc<Mutex<BTreeMap<String, MediaProxy>>>,
    logged_in: AtomicBool,
    /// 平台从安全存储注入的导入密钥（只在本进程内存在，不落普通配置）。
    config_key: Option<Zeroizing<String>>,
}

impl CustomSource {
    pub fn new(config: &SourceConfig) -> Self {
        let engine = Arc::new(Mutex::new(None));
        let sessions = Arc::new(Mutex::new(BTreeMap::new()));
        register_live_instance(&config.data_dir, &config.id, &engine, &sessions);
        Self {
            id: config.id.clone(),
            name: if config.name.trim().is_empty() {
                "自定义源".to_string()
            } else {
                config.name.clone()
            },
            data_dir: config.data_dir.clone(),
            asset_id: config.base.trim().to_string(),
            proxy: config.proxy.clone(),
            manifest: Mutex::new(None),
            state: Arc::new(Mutex::new(InstanceState::default())),
            engine,
            sessions,
            logged_in: AtomicBool::new(false),
            config_key: key_from_config(config),
        }
    }

    fn engine(&self) -> Result<Engine> {
        let guard = self.engine.lock().unwrap_or_else(|p| p.into_inner());
        guard.as_ref().map(Engine::clone_handle).ok_or_else(|| MediaError::Custom {
            code: "NOT_CONNECTED".into(),
            message: "自定义源尚未连接".into(),
            retryable: false,
        })
    }

    fn manifest(&self) -> Result<AssetManifest> {
        self.manifest
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone()
            .ok_or_else(|| MediaError::Other("自定义源元数据不可用".into()))
    }

    fn meta_resolver(&self) -> Option<Arc<DvPlayerAdapter>> {
        match self.engine().ok()? {
            Engine::DvPlayer(adapter) if adapter.definition.has_resolve_meta => Some(adapter),
            _ => None,
        }
    }

    fn flush_state(&self) -> Result<()> {
        store::flush_state(&self.data_dir, &self.id, &self.state)
    }

    fn update_meta(&self, meta: ItemMeta) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.meta.insert(meta.item_id.clone(), meta);
    }

    fn meta_item(&self, id: &str, source_id: &str, meta: &ItemMeta, state: &InstanceState) -> MediaItem {
        let progress = state
            .progress
            .get(id)
            .map(|entry| {
                if entry.duration_seconds > 0 {
                    (entry.position_seconds as f64 / entry.duration_seconds as f64).clamp(0.0, 1.0)
                } else {
                    0.0
                }
            })
            .unwrap_or(0.0);
        MediaItem {
            id: id.to_string(),
            title: meta.title.clone(),
            kind: meta.kind,
            source_id: source_id.to_string(),
            poster_path: meta.poster_path.clone(),
            parent_id: meta.parent_id.clone(),
            parent_title: meta.parent_title.clone(),
            season_number: meta.season_number,
            episode_number: meta.episode_number,
            overview: meta.overview.clone(),
            progress,
            last_played: state.progress.get(id).map(|e| (e.updated_at_ms / 1000) as i64),
            is_favorite: state.favorites.iter().any(|fav| fav == id),
            is_watched: state.watched.get(id).copied(),
            ..MediaItem::default()
        }
    }
}

fn locked_error() -> MediaError {
    MediaError::Custom {
        code: "LOCKED".into(),
        message: "无法打开这个源文件".into(),
        retryable: false,
    }
}

impl MediaSource for CustomSource {
    fn kind(&self) -> &'static str {
        "custom"
    }

    fn name(&self) -> &str {
        &self.name
    }

    fn login(&mut self) -> Result<()> {
        if self.data_dir.trim().is_empty() {
            return Err(MediaError::Other("自定义源缺少数据目录".into()));
        }
        // 实例已在删除流程里登记：不再重建实例目录（bind / 状态落盘都会建目录）。
        if store::instance_deleted(&self.data_dir, &self.id) {
            return Err(MediaError::Custom {
                code: "NOT_CONNECTED".into(),
                message: "自定义源尚未连接".into(),
                retryable: false,
            });
        }
        let manifest = store::read_manifest(&self.data_dir, &self.asset_id)?;
        let package = store::read_package(&self.data_dir, &self.asset_id)?;
        let key_text = self
            .config_key
            .as_ref()
            .map(|key| Zeroizing::new(key.to_string()))
            .or_else(|| unlocked_key(&self.asset_id))
            .or_else(crypto::builtin_key_text);
        let source_bytes = if manifest.encrypted {
            let Some(key_text) = key_text else {
                return Err(locked_error());
            };
            let key = crypto::parse_key(&key_text)?;
            if !crypto::looks_encrypted(&package) {
                return Err(MediaError::Custom {
                    code: "CORRUPT_PACKAGE".into(),
                    message: "加密来源缺少 DVENC 头".into(),
                    retryable: false,
                });
            }
            let opened = crypto::open_container(&package, &key)?;
            if store::sha256_hex(&opened.bytes) != manifest.fingerprint {
                return Err(MediaError::Custom {
                    code: "DECRYPT_FAILED".into(),
                    message: "源文件内容不正确或已被篡改".into(),
                    retryable: false,
                });
            }
            opened.bytes.to_vec()
        } else {
            if store::sha256_hex(&package) != manifest.fingerprint {
                return Err(MediaError::Custom {
                    code: "CORRUPT_PACKAGE".into(),
                    message: "自定义源内容与导入记录不一致".into(),
                    retryable: false,
                });
            }
            package
        };
        let loaded_state = store::load_state(&self.data_dir, &self.id)?;
        *self.state.lock().unwrap_or_else(|p| p.into_inner()) = loaded_state;
        store::bind_instance_asset(&self.data_dir, &self.id, &self.asset_id)?;
        let engine = match manifest.format.as_str() {
            "dvplayer" => {
                let registered = js::inspect_registration(&source_bytes, js::REGISTER_TIMEOUT)?;
                let definition = dvplayer::parse_definition(&registered.definition)?;
                definition.ensure_supported()?;
                let script = JsInstance::new(js::ScriptKind::DvPlayer, source_bytes, self.state.clone())
                    .with_cache(store::instance_dir(&self.data_dir, &self.id).join("cache.sqlite"));
                script.ensure_started()?;
                let adapter = DvPlayerAdapter::new(
                    definition,
                    script,
                    manifest.clone(),
                    self.state.clone(),
                    self.id.clone(),
                    self.proxy.clone(),
                    self.data_dir.clone(),
                );
                #[cfg(test)]
                let adapter = if TEST_LOOPBACK.load(Ordering::Relaxed) {
                    adapter.allow_loopback_for_tests()
                } else {
                    adapter
                };
                self.name = adapter.definition.name.clone();
                Engine::DvPlayer(Arc::new(adapter))
            }
            "tvbox" => {
                let adapter = TvBoxAdapter::new(manifest.clone(), self.state.clone(), self.id.clone(), self.proxy.clone())?;
                #[cfg(test)]
                let adapter = if TEST_LOOPBACK.load(Ordering::Relaxed) {
                    adapter.allow_loopback_for_tests()
                } else {
                    adapter
                };
                Engine::TvBox(Arc::new(adapter))
            }
            other => {
                return Err(MediaError::Custom {
                    code: "UNSUPPORTED".into(),
                    message: format!("不支持的自定义源格式：{other}"),
                    retryable: false,
                });
            }
        };
        *self.engine.lock().unwrap_or_else(|p| p.into_inner()) = Some(engine);
        *self.manifest.lock().unwrap_or_else(|p| p.into_inner()) = Some(manifest);
        self.logged_in.store(true, Ordering::SeqCst);
        Ok(())
    }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.libraries(),
            Engine::TvBox(adapter) => adapter.libraries(),
        };
        self.flush_state().ok();
        result
    }

    fn items(&self, library_id: &str, page: i32, page_size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.items(library_id, page, page_size, query),
            Engine::TvBox(adapter) => adapter.items(library_id, page, page_size, query),
        };
        self.flush_state().ok();
        result
    }

    fn children(&self, parent_id: &str, page: i32, page_size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.children(parent_id, page, page_size, query),
            Engine::TvBox(adapter) => adapter.children(parent_id, page, page_size, query),
        };
        self.flush_state().ok();
        result
    }

    fn genres(&self, scope_id: &str) -> Result<Vec<Genre>> {
        match self.engine()? {
            Engine::DvPlayer(_) => Ok(Vec::new()),
            Engine::TvBox(adapter) => adapter.genres(scope_id),
        }
    }

    fn home_feed(&self) -> Result<Option<HomeFeed>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.home(),
            Engine::TvBox(_) => return Ok(None),
        };
        self.flush_state().ok();
        unsupported_as_none(result)
    }

    fn filter_definitions(&self) -> Result<Option<Vec<FilterDefinition>>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.filters(),
            Engine::TvBox(_) => return Ok(None),
        };
        self.flush_state().ok();
        unsupported_as_none(result)
    }

    fn filter_definitions_scoped(
        &self,
        scope_id: Option<&str>,
        query: &ListQuery,
    ) -> Result<Option<Vec<FilterDefinition>>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.filters_scoped(scope_id, query),
            Engine::TvBox(_) => return Ok(None),
        };
        self.flush_state().ok();
        unsupported_as_none(result)
    }

    fn live_programmes(&self, channel_id: &str, refresh: bool) -> Result<Vec<LiveProgramme>> {
        match self.engine()? {
            Engine::DvPlayer(adapter) => {
                let result = adapter.live_programmes(channel_id, refresh)?;
                self.flush_state().ok();
                Ok(result)
            }
            Engine::TvBox(_) => Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持直播节目单".into(),
                retryable: false,
            }),
        }
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.search(query),
            Engine::TvBox(adapter) => adapter.search(query),
        };
        self.flush_state().ok();
        result
    }

    fn search_library(
        &self,
        library_id: &str,
        query: &str,
        page: i32,
        page_size: i32,
        options: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.search_library(library_id, query, page, page_size, options),
            Engine::TvBox(adapter) => adapter.search_library(library_id, query, page, page_size),
        };
        self.flush_state().ok();
        result
    }

    fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        let result = match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.detail(item_id),
            Engine::TvBox(adapter) => adapter.detail(item_id),
        }?;
        self.flush_state().ok();
        Ok(result)
    }

    fn versions(&self, item_id: &str) -> Result<Vec<crate::models::ItemSource>> {
        match self.engine()? {
            Engine::DvPlayer(adapter) => Ok(adapter.versions(item_id)),
            Engine::TvBox(_) => Ok(Vec::new()),
        }
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        let engine = self.engine()?;
        match engine {
            Engine::DvPlayer(adapter) => {
                let plan = adapter.play_plan(item_id)?;
                self.flush_state().ok();
                if let Some(processor) = &plan.processor {
                    if processor.playlist || processor.request {
                        let (source, proxy) = session::start_play_session(&self.id, plan, adapter)?;
                        let mut sessions = self.sessions.lock().unwrap_or_else(|p| p.into_inner());
                        sessions.insert(source.item_id.clone(), proxy);
                        return Ok(source);
                    }
                }
                Ok(plan.source)
            }
            Engine::TvBox(adapter) => {
                let play = adapter.play_source(item_id)?;
                self.flush_state().ok();
                Ok(play)
            }
        }
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        match self.engine()? {
            Engine::DvPlayer(adapter) => adapter.image_source(path),
            Engine::TvBox(adapter) => adapter.image_source(path),
        }
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        let resolver = self.meta_resolver();
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        hydrate_records(&mut state);
        if let Some(adapter) = resolver {
            let now = Instant::now();
            let InstanceState { records, meta, meta_requested_at, .. } = &mut *state;
            let mut missing: Vec<_> = records.iter()
                .filter(|record| {
                    let episode = record.episode_number.is_some() || record.series_id.is_some()
                        || meta.get(&record.item_id).is_some_and(|m| m.kind == MediaKind::Episode);
                    missing_title(&record.title) || record.poster_path.is_none()
                        || (episode && record.series_title.is_none())
                })
                .filter(|record| can_request_meta(meta_requested_at, &record.item_id, now))
                .collect();
            missing.sort_by_key(|r| (meta_requested_at.get(&r.item_id).copied(), std::cmp::Reverse(r.last_played)));
            let pending: Vec<_> = missing.into_iter().take(5).map(|r| {
                meta_requested_at.insert(r.item_id.clone(), now);
                r.item_id.clone()
            }).collect();
            if !pending.is_empty() {
                drop(state);
                for id in pending {
                    // 补齐失败不影响续播。脚本调用期间不能持有共享的状态锁。
                    let _ = adapter.resolve_meta(&id);
                }
                state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                hydrate_records(&mut state);
            }
        }
        let mut records = state.records.clone();
        drop(state);
        self.flush_state().ok();
        records.sort_by_key(|r| std::cmp::Reverse(r.last_played.unwrap_or(0)));
        Ok(records)
    }

    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        let item_id = dvplayer::play_unit(item_id);
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if !state.progress.contains_key(item_id)
            && state.meta.get(item_id).is_none_or(|meta| missing_title(&meta.title))
        {
            if let Some(adapter) = self.meta_resolver() {
                let now = Instant::now();
                if can_request_meta(&state.meta_requested_at, item_id, now) {
                    state.meta_requested_at.insert(item_id.to_string(), now);
                    drop(state);
                    let _ = adapter.resolve_meta(item_id);
                    state = self.state.lock().unwrap_or_else(|p| p.into_inner());
                }
            }
        }
        let now = store::now_ms();
        let position = position.max(0) as u64;
        let duration = duration.max(0) as u64;
        state.progress.insert(
            item_id.to_string(),
            ProgressEntry { position_seconds: position, duration_seconds: duration, updated_at_ms: now },
        );
        let InstanceState { records, meta, .. } = &mut *state;
        let record = if let Some(index) = records.iter().position(|r| r.item_id == item_id) {
            &mut records[index]
        } else {
            records.push(PlayRecord {
                item_id: item_id.to_string(),
                title: "播放记录".into(),
                source_id: self.id.clone(),
                ..PlayRecord::default()
            });
            records.last_mut().unwrap()
        };
        record.position_seconds = position;
        record.duration_seconds = duration;
        record.last_played = Some((now / 1000) as i64);
        hydrate_record(record, meta);
        if state.records.len() > 500 {
            let excess = state.records.len() - 500;
            let InstanceState { records, meta_requested_at, .. } = &mut *state;
            for record in records.drain(..excess) {
                meta_requested_at.remove(&record.item_id);
            }
        }
        state.dirty = true;
        drop(state);
        self.flush_state()
    }

    fn set_favorite(&self, item_id: &str, favorite: bool) -> Result<()> {
        let item_id = dvplayer::play_unit(item_id);
        let has_meta = {
            let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
            state.meta.contains_key(item_id)
        };
        if has_meta == false {
            // 没有详情缓存时取一次详情以拿到标题/海报（失败不阻止收藏）。
            let _ = self.detail(item_id);
        }
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if favorite {
            if !state.favorites.iter().any(|fav| fav == item_id) {
                state.favorites.push(item_id.to_string());
                if state.favorites.len() > 500 {
                    state.favorites.remove(0);
                }
            }
        } else {
            state.favorites.retain(|fav| fav != item_id);
        }
        state.dirty = true;
        drop(state);
        self.flush_state()
    }

    fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        let page = page.max(1);
        let page_size = page_size.clamp(1, 500);
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let mut items = Vec::new();
        for id in &state.favorites {
            let meta = state.meta.get(id).cloned().unwrap_or_else(|| ItemMeta {
                item_id: id.clone(),
                title: "收藏条目".into(),
                kind: MediaKind::Unknown,
                ..ItemMeta::default()
            });
            items.push(self.meta_item(id, &self.id, &meta, &state));
        }
        let total = items.len() as i64;
        let offset = ((page - 1) as usize).saturating_mul(page_size as usize);
        let slice: Vec<MediaItem> = items.into_iter().skip(offset).take(page_size as usize).collect();
        let has_more = Some(offset + slice.len() < total as usize);
        Ok(Paged { items: slice, total, page, page_size, has_more, next_cursor: None, meta: None })
    }

    fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        let item_id = dvplayer::play_unit(item_id);
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.watched.insert(item_id.to_string(), watched);
        state.dirty = true;
        drop(state);
        self.flush_state()
    }

    fn remove_play_record(&self, item_id: &str) -> Result<()> {
        let item_id = dvplayer::play_unit(item_id);
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.progress.remove(item_id);
        state.meta_requested_at.remove(item_id);
        state.records.retain(|record| record.item_id != item_id);
        state.dirty = true;
        drop(state);
        self.flush_state()
    }
}

fn can_request_meta(requested: &BTreeMap<String, Instant>, id: &str, now: Instant) -> bool {
    requested.get(id).is_none_or(|at| now.duration_since(*at) >= Duration::from_secs(60))
}

fn missing_title(title: &str) -> bool {
    title.is_empty() || title == "播放记录"
}

fn hydrate_records(state: &mut InstanceState) {
    for record in &mut state.records {
        state.dirty |= hydrate_record(record, &state.meta);
    }
}

fn hydrate_record(record: &mut PlayRecord, cache: &BTreeMap<String, ItemMeta>) -> bool {
    fn fill<T: Clone>(field: &mut Option<T>, value: Option<&T>) -> bool {
        if field.is_none() && value.is_some() {
            *field = value.cloned();
            return true;
        }
        false
    }

    let mut changed = false;
    if let Some(meta) = cache.get(&record.item_id) {
        if missing_title(&record.title) && !missing_title(&meta.title) {
            record.title.clone_from(&meta.title);
            changed = true;
        }
        changed |= fill(&mut record.series_title, meta.series_title.as_ref());
        changed |= fill(&mut record.parent_id, meta.parent_id.as_ref());
        changed |= fill(&mut record.series_id, meta.series_id.as_ref());
        changed |= fill(&mut record.season_number, meta.season_number.as_ref());
        changed |= fill(&mut record.episode_number, meta.episode_number.as_ref());
        changed |= fill(&mut record.poster_path, meta.poster_path.as_ref());
        changed |= fill(&mut record.backdrop_path, meta.backdrop_path.as_ref());
    }
    // 旧记录可能只保留父级 ID，后续浏览剧集时才会缓存整剧信息。
    if record.series_title.is_some() && record.poster_path.is_some() && record.backdrop_path.is_some() {
        return changed;
    }
    for id in [record.series_id.as_ref(), record.parent_id.as_ref()].into_iter().flatten() {
        let Some(parent) = cache.get(id) else { continue };
        let title = parent.series_title.as_ref().or_else(|| {
            (parent.kind == MediaKind::Series && !missing_title(&parent.title)).then_some(&parent.title)
        });
        changed |= fill(&mut record.series_title, title);
        changed |= fill(&mut record.poster_path, parent.poster_path.as_ref());
        changed |= fill(&mut record.backdrop_path, parent.backdrop_path.as_ref());
    }
    changed
}

impl Drop for CustomSource {
    fn drop(&mut self) {
        if let Ok(mut sessions) = self.sessions.lock() {
            sessions.clear();
        }
        let _ = self.flush_state();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_progress_save_is_retried_with_later_changes() {
        let temp = tempfile::tempdir().unwrap();
        let source = CustomSource::new(&SourceConfig {
            id: "retry".into(),
            data_dir: temp.path().to_string_lossy().into_owned(),
            ..Default::default()
        });
        let path = store::state_path(&source.data_dir, &source.id);
        std::fs::create_dir_all(&path).unwrap();
        assert!(source.report_progress("episode", 30, 120).is_err());
        assert!(source.state.lock().unwrap().dirty);
        std::fs::remove_dir(&path).unwrap();
        source.state.lock().unwrap().store_set("key".into(), "value".into()).unwrap();
        source.flush_state().unwrap();
        let saved = store::load_state(&source.data_dir, &source.id).unwrap();
        assert_eq!(saved.progress["episode"].position_seconds, 30);
        assert_eq!(saved.store["key"], "value");
        assert!(!source.state.lock().unwrap().dirty);
    }
}
