//! 自定义源的私有资产与实例状态存储。
//!
//! 目录布局（都在用户数据目录下，权限 0700/0600）：
//!
//! ```text
//! <data_dir>/custom-sources/
//!   assets/<asset_id>/manifest.json   非敏感元数据 / 权限 / 分类快照 / 订阅地址（私有）
//!   assets/<asset_id>/package.bin     原始导入字节（明文 JS/JSON 或 DVENC 密文）
//!   assets/<asset_id>/package.prev    上次成功版本（更新失败/回滚用）
//!   instances/<instance_id>/state.json 设置、站点选择、收藏、进度、记录、脚本 KV
//!   staging/<stage_id>/package.bin     预览暂存；确认前不生效
//!   staging/<stage_id>/meta.json
//! ```
//!
//! 普通 `SourceConfig` 只保存 `kind = "custom"` 与 `base = asset_id` 引用；
//! 私有资产与实例状态通过 WebDAV v2 的端到端加密 `customSources` 分区同步，
//! 不进入日志、明文备份或普通 `sources` 分区。

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::error::{MediaError, Result};
use crate::models::{MediaKind, PlayRecord};

pub const STORE_SUBDIR: &str = "custom-sources";
pub const MAX_STORE_BYTES: usize = 5 * 1024 * 1024;
pub const STAGE_TTL_MS: u64 = 24 * 3600 * 1000;

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Permissions {
    /// 脚本 API 请求允许访问的域名。
    pub domains: Vec<String>,
    /// 播放清单、分片和媒体请求允许访问的域名。
    #[serde(default)]
    pub media_domains: Vec<String>,
    /// 海报、剧照等图片请求允许访问的域名。
    #[serde(default)]
    pub image_domains: Vec<String>,
    /// 必需的宿主能力，例如 `html` / `http` / `crypto` / `storage`。
    pub capabilities: Vec<String>,
    /// 可选能力；未知时只隐藏对应功能，不阻止整个源导入。
    #[serde(default)]
    pub optional_capabilities: Vec<String>,
    /// 宿主无法安全提供的声明能力及原因。
    pub unsupported: Vec<String>,
    /// 必需能力或协议版本不可用时，禁止确认执行的原因。
    #[serde(default)]
    pub required_unsupported: Vec<String>,
    /// 来源声明允许明文 HTTP（仍需用户逐来源确认）。
    pub http: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SettingsField {
    pub key: String,
    pub label: String,
    /// `url` / `text` / `number` / `select` / `bool`。
    #[serde(rename = "type")]
    pub kind: String,
    pub required: bool,
    pub default: Value,
    pub help: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub min: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub step: Option<f64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub options: Vec<FieldOption>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FieldOption {
    pub label: String,
    pub value: Value,
    #[serde(default)]
    pub home: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TvBoxSiteSummary {
    pub key: String,
    pub name: String,
    #[serde(rename = "type")]
    pub site_type: i64,
    pub api: String,
    #[serde(default)]
    pub ext_kind: String,
    /// `supported` / `unsupported`
    pub status: String,
    #[serde(default)]
    pub reason: String,
    pub searchable: bool,
    pub quick_search: bool,
    pub filterable: bool,
    #[serde(default)]
    pub http: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct TvBoxLiveSummary {
    pub name: String,
    #[serde(rename = "type")]
    pub live_type: i64,
    pub url: String,
    pub ua: String,
    pub referer: String,
    pub status: String,
    pub reason: String,
    pub http: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct TvBoxSummary {
    pub warehouses: Vec<Warehouse>,
    pub sites: Vec<TvBoxSiteSummary>,
    pub lives: Vec<TvBoxLiveSummary>,
    pub parse_count: usize,
    pub spider_present: bool,
    pub spider_declared_md5: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Warehouse {
    pub name: String,
    /// 原始地址只存私有 manifest / staging；预览接口只回 `host`。
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub host: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct PlaylistSummary {
    pub channel_count: usize,
    pub groups: Vec<String>,
    pub tvg_urls: Vec<String>,
}

fn default_manifest_schema() -> i64 { 1 }
fn default_manifest_revision() -> i64 { 1 }

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AssetManifest {
    pub asset_id: String,
    /// `dvplayer` / `tvbox` / `playlist`
    pub format: String,
    pub source_format_code: u8,
    pub display_name: String,
    pub version: String,
    pub author: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub definition_id: String,
    /// 协议名称；DVPlayer 为 `dvplayer`。
    pub api: String,
    /// 协议主版本与兼容修订版本；旧清单缺省按 v1 处理。
    #[serde(default = "default_manifest_schema")]
    pub schema: i64,
    #[serde(default = "default_manifest_revision")]
    pub revision: i64,
    /// 当前核心根据声明和已实现方法计算出的可用功能。
    #[serde(default)]
    pub features: Vec<String>,
    /// DVENC 容器版本；明文输入为 0。
    #[serde(default)]
    pub container_version: u8,
    pub requires: Vec<String>,
    pub allow_http_declared: bool,
    pub permissions: Permissions,
    /// 原始导入字节的 SHA-256（hex）。
    pub fingerprint: String,
    pub encrypted: bool,
    pub signature_present: bool,
    /// `unsigned` / `encrypted-local` / `signed-unverified`
    pub trust: String,
    pub settings_fields: Vec<SettingsField>,
    pub allowed_hosts: Vec<String>,
    /// 脚本声明的缓存 TTL（秒）。
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub cache_seconds: BTreeMap<String, u64>,
    /// 订阅原址（可能带令牌）：只在私有存储和端到端加密同步分区，不进入日志或普通配置。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub source_url: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub user_agent: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub etag: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_modified: Option<String>,
    pub fetched_at_ms: u64,
    /// 可选内嵌图标（加密包解出的 PNG 的 Base64，无前缀）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_png: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tvbox: Option<TvBoxSummary>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub playlist: Option<PlaylistSummary>,
    /// 上次成功更新的指纹与权限摘要（用于显示变化）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub previous_fingerprint: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub live_source_urls: Vec<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StagingMeta {
    pub stage_id: String,
    pub manifest: AssetManifest,
    pub created_at_ms: u64,
    /// 输入来源：`file:<name>` 或 `url`（URL 只在私有暂存里）。
    #[serde(default)]
    pub input_name: String,
    #[serde(default)]
    pub needs_key: bool,
    /// 多仓配置的当前层级（递归已选路径）。
    #[serde(default)]
    pub warehouse_parent: Vec<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct ProgressEntry {
    pub position_seconds: u64,
    pub duration_seconds: u64,
    pub updated_at_ms: u64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ItemMeta {
    pub item_id: String,
    pub title: String,
    pub kind: MediaKind,
    pub poster_path: Option<String>,
    pub backdrop_path: Option<String>,
    pub parent_id: Option<String>,
    pub parent_title: Option<String>,
    pub series_id: Option<String>,
    pub series_title: Option<String>,
    pub season_number: Option<i32>,
    pub episode_number: Option<i32>,
    pub overview: Option<String>,
}

/// 磁盘和同步仍用普通 JSON 对象。只在加载时统计一次 UTF-8 字节数。
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(from = "BTreeMap<String, String>")]
pub struct ScriptStore {
    entries: Arc<BTreeMap<String, String>>,
    bytes: usize,
}

impl From<BTreeMap<String, String>> for ScriptStore {
    fn from(entries: BTreeMap<String, String>) -> Self {
        let bytes = entries.iter().map(|(k, v)| k.len() + v.len()).sum();
        Self { entries: Arc::new(entries), bytes }
    }
}

impl Serialize for ScriptStore {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> std::result::Result<S::Ok, S::Error> {
        self.entries.as_ref().serialize(serializer)
    }
}

impl std::ops::Deref for ScriptStore {
    type Target = BTreeMap<String, String>;

    fn deref(&self) -> &Self::Target {
        &self.entries
    }
}

impl ScriptStore {
    pub fn insert(&mut self, key: String, value: String) -> Option<String> {
        let key_len = key.len();
        self.bytes += key_len + value.len();
        let old = Arc::make_mut(&mut self.entries).insert(key, value);
        if let Some(previous) = &old {
            self.bytes -= key_len + previous.len();
        }
        old
    }

    fn remove(&mut self, key: &str) -> Option<String> {
        let old = Arc::make_mut(&mut self.entries).remove(key)?;
        self.bytes -= key.len() + old.len();
        Some(old)
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct InstanceState {
    pub settings: BTreeMap<String, Value>,
    pub allow_http_confirmed: bool,
    /// TVBox 已选站点 key（∅ 为脚本/list 源）。
    pub enabled_sites: Vec<String>,
    /// 直播条目下标（针对 manifest.lives）。
    pub enabled_lives: Vec<usize>,
    pub default_site: Option<String>,
    pub hidden_sites: Vec<String>,
    pub favorites: Vec<String>,
    pub watched: BTreeMap<String, bool>,
    pub progress: BTreeMap<String, ProgressEntry>,
    pub records: Vec<PlayRecord>,
    /// DVPlayer `store.get/set/remove` 的持久化（上限 5 MiB）。
    pub store: ScriptStore,
    /// 同一连接的适配器和播放记录共用写入顺序，不阻塞状态读写。
    #[serde(skip)]
    flush_gate: Arc<Mutex<()>>,
    pub meta: BTreeMap<String, ItemMeta>,
    /// 仅在本次连接内限流。旧版 metaAttempted 包含失败请求，不能当作已补齐。
    #[serde(skip)]
    pub meta_requested_at: BTreeMap<String, std::time::Instant>,
    pub last_accessed_ms: u64,
    /// 脚本 KV / 元数据有改动、尚未落盘。
    #[serde(skip)]
    pub dirty: bool,
}

impl InstanceState {
    pub fn merged_settings(&self, fields: &[SettingsField]) -> BTreeMap<String, Value> {
        let mut out = BTreeMap::new();
        for field in fields {
            let value = self.settings.get(&field.key).cloned().unwrap_or_else(|| field.default.clone());
            out.insert(field.key.clone(), value);
        }
        // 保留用户额外键（脚本自行扩展时也能读到）
        for (key, value) in &self.settings {
            out.entry(key.clone()).or_insert_with(|| value.clone());
        }
        out
    }

    pub fn set_setting(&mut self, key: String, value: Value) {
        self.settings.insert(key, value);
    }

    pub fn store_get(&self, key: &str) -> Option<String> {
        self.store.get(key).cloned()
    }

    pub fn store_set(&mut self, key: String, value: String) -> Result<()> {
        if key.len() > 1024 {
            return Err(store_error("存储键过长"));
        }
        let previous = self.store.get(&key);
        let replaced = previous.map_or(0, |old| key.len() + old.len());
        if self.store.bytes - replaced + key.len() + value.len() > MAX_STORE_BYTES {
            return Err(store_error("脚本存储超过 5 MiB 上限"));
        }
        if previous == Some(&value) {
            return Ok(());
        }
        self.store.insert(key, value);
        self.dirty = true;
        Ok(())
    }

    pub fn store_remove(&mut self, key: &str) {
        if self.store.contains_key(key) {
            self.store.remove(key);
            self.dirty = true;
        }
    }
}

fn store_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "STORE_LIMIT".into(),
        message: message.to_string(),
        retryable: false,
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub fn root(data_dir: &str) -> PathBuf {
    Path::new(data_dir.trim()).join(STORE_SUBDIR)
}

pub fn assets_dir(data_dir: &str) -> PathBuf {
    root(data_dir).join("assets")
}

pub fn instances_dir(data_dir: &str) -> PathBuf {
    root(data_dir).join("instances")
}

pub fn staging_dir(data_dir: &str) -> PathBuf {
    root(data_dir).join("staging")
}

/// 把任意 id 映射成安全目录名：`[A-Za-z0-9_-]{1,96}` 原样，其它用 SHA-256 派生。
pub fn safe_name(id: &str) -> String {
    let valid = !id.is_empty()
        && id.len() <= 96
        && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_');
    if valid {
        return id.to_string();
    }
    let hash = sha256_hex(id.as_bytes());
    format!("h-{}", &hash[..32])
}

pub fn asset_dir(data_dir: &str, asset_id: &str) -> PathBuf {
    assets_dir(data_dir).join(safe_name(asset_id))
}

pub fn instance_dir(data_dir: &str, instance_id: &str) -> PathBuf {
    instances_dir(data_dir).join(safe_name(instance_id))
}

pub fn stage_dir(data_dir: &str, stage_id: &str) -> PathBuf {
    staging_dir(data_dir).join(safe_name(stage_id))
}

pub fn manifest_path(data_dir: &str, asset_id: &str) -> PathBuf {
    asset_dir(data_dir, asset_id).join("manifest.json")
}

pub fn package_path(data_dir: &str, asset_id: &str) -> PathBuf {
    asset_dir(data_dir, asset_id).join("package.bin")
}

pub fn state_path(data_dir: &str, instance_id: &str) -> PathBuf {
    instance_dir(data_dir, instance_id).join("state.json")
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let digest = Sha256::digest(bytes);
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn ensure_private_dir(path: &Path) -> Result<()> {
    fs::create_dir_all(path).map_err(|err| MediaError::Other(format!("无法创建私有存储目录：{err}")))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o700));
    }
    Ok(())
}

pub fn write_atomic(path: &Path, bytes: &[u8]) -> Result<()> {
    let Some(parent) = path.parent() else {
        return Err(MediaError::Other("存储路径无效".into()));
    };
    ensure_private_dir(parent)?;
    static SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp = parent.join(format!(
        ".{}.{}.{}.tmp",
        path.file_name().and_then(|n| n.to_str()).unwrap_or("file"),
        std::process::id(),
        seq
    ));
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        use std::io::Write;
        let mut file = fs::OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .mode(0o600)
            .open(&tmp)
            .map_err(|err| MediaError::Other(format!("无法写入临时文件：{err}")))?;
        if let Err(err) = file.write_all(bytes) {
            let _ = fs::remove_file(&tmp);
            return Err(MediaError::Other(format!("写入失败：{err}")));
        }
    }
    #[cfg(not(unix))]
    {
        if let Err(err) = fs::write(&tmp, bytes) {
            let _ = fs::remove_file(&tmp);
            return Err(MediaError::Other(format!("写入失败：{err}")));
        }
    }
    if let Err(err) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(MediaError::Other(format!("原子替换失败：{err}")));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

pub fn write_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    let bytes = serde_json::to_vec(value).map_err(|_| MediaError::Other("存储序列化失败".into()))?;
    write_atomic(path, &bytes)
}

pub fn read_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Result<T> {
    let bytes = fs::read(path).map_err(|err| MediaError::Other(format!("读取私有存储失败：{err}")))?;
    serde_json::from_slice(&bytes).map_err(|_| MediaError::Other("私有存储内容损坏".into()))
}

struct StoreLock {
    root: PathBuf,
    gate: Mutex<()>,
}

// 注册表只负责查找同一数据目录的锁，持有注册表锁时不访问磁盘。
fn store_lock(data_dir: &str) -> Arc<StoreLock> {
    static LOCKS: Mutex<BTreeMap<PathBuf, Weak<StoreLock>>> = Mutex::new(BTreeMap::new());
    let root = root(data_dir);
    let mut locks = LOCKS.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(lock) = locks.get(&root).and_then(Weak::upgrade) {
        return lock;
    }
    locks.retain(|_, lock| lock.strong_count() > 0);
    let lock = Arc::new(StoreLock { root: root.clone(), gate: Mutex::new(()) });
    locks.insert(root, Arc::downgrade(&lock));
    lock
}

impl StoreLock {
    fn enter(&self) -> Result<MutexGuard<'_, ()>> {
        let guard = self.gate.lock().unwrap_or_else(|p| p.into_inner());
        recover_restore(&self.root)?;
        Ok(guard)
    }
}

fn asset_io_error(action: &str, err: std::io::Error) -> MediaError {
    MediaError::Other(format!("{action}：{err}"))
}

fn asset_transaction_paths(data_dir: &str, asset_id: &str) -> (PathBuf, PathBuf, PathBuf) {
    let active = asset_dir(data_dir, asset_id);
    let name = safe_name(asset_id);
    let new = assets_dir(data_dir).join(format!("{name}.new"));
    let old = assets_dir(data_dir).join(format!("{name}.old"));
    (active, new, old)
}

/// Return whether a safe, flat asset directory exists.  In particular, never
/// follow a symlink or recursively remove an unexpected nested directory.
fn asset_directory_state(path: &Path) -> Result<bool> {
    let kind = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata.file_type(),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(err) => return Err(asset_io_error("检查资产目录失败", err)),
    };
    if !kind.is_dir() {
        return Err(MediaError::Other(format!("资产路径不是安全目录：{}", path.display())));
    }
    for entry in fs::read_dir(path).map_err(|err| asset_io_error("读取资产目录失败", err))? {
        let entry = entry.map_err(|err| asset_io_error("读取资产目录项失败", err))?;
        let kind = entry.file_type().map_err(|err| asset_io_error("检查资产目录项失败", err))?;
        if !kind.is_file() {
            return Err(MediaError::Other(format!("资产目录包含不受支持的子目录或链接：{}", entry.path().display())));
        }
    }
    Ok(true)
}

fn remove_asset_directory(path: &Path) -> Result<()> {
    if !asset_directory_state(path)? {
        return Ok(());
    }
    for entry in fs::read_dir(path).map_err(|err| asset_io_error("读取待删除资产目录失败", err))? {
        let entry = entry.map_err(|err| asset_io_error("读取待删除资产目录项失败", err))?;
        fs::remove_file(entry.path()).map_err(|err| asset_io_error("删除资产文件失败", err))?;
    }
    fs::remove_dir(path).map_err(|err| asset_io_error("删除资产目录失败", err))
}

fn copy_asset_files(active: &Path, new: &Path) -> Result<()> {
    for entry in fs::read_dir(active).map_err(|err| asset_io_error("读取旧资产目录失败", err))? {
        let entry = entry.map_err(|err| asset_io_error("读取旧资产目录项失败", err))?;
        let name = entry.file_name();
        if matches!(name.to_str(), Some("manifest.json") | Some("package.bin") | Some("package.prev")) {
            continue;
        }
        fs::copy(entry.path(), new.join(name)).map_err(|err| asset_io_error("复制资产附属文件失败", err))?;
    }
    Ok(())
}

fn asset_cleanup_error(error: MediaError, path: &Path) -> MediaError {
    match remove_asset_directory(path) {
        Ok(()) => error,
        Err(cleanup) => MediaError::Other(format!("{error}；清理事务目录失败：{cleanup}")),
    }
}

/// Recover one asset while the caller holds the store lock.
fn recover_asset_paths(active: &Path, new: &Path, old: &Path) -> Result<()> {
    let active_exists = asset_directory_state(active)?;
    let new_exists = asset_directory_state(new)?;
    let old_exists = asset_directory_state(old)?;
    match (active_exists, new_exists, old_exists) {
        (false, false, false) | (true, false, false) => {}
        // No backup means the new directory was never committed.  This also
        // removes interrupted initial-import staging.
        (true, true, false) | (false, true, false) => remove_asset_directory(new)?,
        // The old directory was moved aside but the new one was not moved in.
        (false, false, true) => {
            fs::rename(old, active).map_err(|err| asset_io_error("恢复旧资产目录失败", err))?;
        }
        // The new directory is active; only backup cleanup remains.
        (true, false, true) => remove_asset_directory(old)?,
        // The process stopped between the two renames.  Restore the old
        // directory before discarding the uncommitted new directory.
        (false, true, true) => {
            fs::rename(old, active).map_err(|err| asset_io_error("回滚未提交资产目录失败", err))?;
            remove_asset_directory(new)?;
        }
        // This is not produced by the two-rename sequence.  Keep the visible
        // active directory and conservatively discard only transaction copies.
        (true, true, true) => {
            remove_asset_directory(new)?;
            remove_asset_directory(old)?;
        }
    }
    Ok(())
}

fn recover_asset_inner(data_dir: &str, asset_id: &str) -> Result<()> {
    let (active, new, old) = asset_transaction_paths(data_dir, asset_id);
    recover_asset_paths(&active, &new, &old)
}

/// Recover all assets while the caller holds the store lock.
fn recover_assets_inner(data_dir: &str) -> Result<()> {
    let dir = assets_dir(data_dir);
    let entries = match fs::read_dir(&dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(err) => return Err(asset_io_error("读取资产根目录失败", err)),
    };
    let mut transactions: BTreeMap<String, (PathBuf, PathBuf, PathBuf)> = BTreeMap::new();
    for entry in entries {
        let entry = entry.map_err(|err| asset_io_error("读取资产根目录项失败", err))?;
        let kind = entry.file_type().map_err(|err| asset_io_error("检查资产根目录项失败", err))?;
        if kind.is_symlink() {
            return Err(MediaError::Other(format!("资产根目录包含链接：{}", entry.path().display())));
        }
        if !kind.is_dir() {
            continue;
        }
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            return Err(MediaError::Other("资产目录名不是有效 UTF-8".into()));
        };
        let base = name.strip_suffix(".new").or_else(|| name.strip_suffix(".old")).unwrap_or(name);
        if base.is_empty() {
            return Err(MediaError::Other("事务目录名无效".into()));
        }
        transactions.entry(base.to_string()).or_insert_with(|| {
            (
                dir.join(base),
                dir.join(format!("{base}.new")),
                dir.join(format!("{base}.old")),
            )
        });
    }
    for (_, (active, new, old)) in transactions {
        recover_asset_paths(&active, &new, &old)?;
    }
    Ok(())
}

pub(super) struct RestoreItem<'a> {
    pub id: &'a str,
    pub name: String,
    pub manifest: AssetManifest,
    pub package: Vec<u8>,
    pub state: InstanceState,
}

#[derive(Serialize, Deserialize)]
struct RestoreSwap {
    asset: bool,
    name: String,
    existed: bool,
    delete: bool,
}

impl RestoreSwap {
    fn paths(&self, root: &Path) -> (PathBuf, PathBuf, PathBuf) {
        let dir = root.join(if self.asset { "assets" } else { "instances" });
        let active = dir.join(&self.name);
        (active.clone(), active.with_extension("new"), active.with_extension("old"))
    }
}

// 所有目录完成切换后才把 pending 改名为 committed。中断后先按批次恢复，
// 不能让单资产的恢复逻辑把部分切换误认成已提交。
fn finish_restore(root: &Path, swaps: &[RestoreSwap], committed: bool) -> Result<()> {
    for swap in swaps.iter().rev() {
        if safe_name(&swap.name) != swap.name {
            return Err(MediaError::Other("同步事务目录名无效".into()));
        }
        let (active, new, old) = swap.paths(root);
        if committed {
            remove_asset_directory(&old)?;
        } else {
            if asset_directory_state(&old)? {
                remove_asset_directory(&active)?;
                fs::rename(&old, &active).map_err(|err| asset_io_error("回滚同步目录失败", err))?;
            } else if !swap.existed {
                remove_asset_directory(&active)?;
            }
            remove_asset_directory(&new)?;
        }
    }
    Ok(())
}

fn recover_restore(root: &Path) -> Result<()> {
    for (file, committed) in [("restore.pending", false), ("restore.committed", true)] {
        let path = root.join(file);
        if path.try_exists().map_err(|err| asset_io_error("检查同步事务失败", err))? {
            let swaps: Vec<RestoreSwap> = read_json(&path)?;
            finish_restore(root, &swaps, committed)?;
            fs::remove_file(path).map_err(|err| asset_io_error("清理同步事务失败", err))?;
        }
    }
    Ok(())
}

fn stage_restore(
    root: &Path,
    swaps: &mut Vec<RestoreSwap>,
    asset: bool,
    id: &str,
    files: Option<[(&str, &[u8]); 2]>,
) -> Result<()> {
    let mut swap = RestoreSwap { asset, name: safe_name(id), existed: false, delete: files.is_none() };
    let (active, new, old) = swap.paths(root);
    recover_asset_paths(&active, &new, &old)?;
    swap.existed = asset_directory_state(&active)?;
    let Some(files) = files else {
        if swap.existed {
            swaps.push(swap);
        }
        return Ok(());
    };
    if swap.existed && files.iter().all(|(name, bytes)| fs::read(active.join(name)).is_ok_and(|data| data == *bytes)) {
        return Ok(());
    }
    let existed = swap.existed;
    swaps.push(swap);
    ensure_private_dir(&new)?;
    if existed {
        if asset {
            copy_asset_files(&active, &new)?;
            let previous = active.join("package.bin");
            if previous.try_exists().map_err(|err| asset_io_error("检查旧内容包失败", err))? {
                fs::copy(previous, new.join("package.prev")).map_err(|err| asset_io_error("备份旧内容包失败", err))?;
            }
        } else {
            for entry in fs::read_dir(&active).map_err(|err| asset_io_error("读取实例目录失败", err))? {
                let entry = entry.map_err(|err| asset_io_error("读取实例文件失败", err))?;
                if !matches!(entry.file_name().to_str(), Some("asset.txt" | "state.json")) {
                    fs::copy(entry.path(), new.join(entry.file_name())).map_err(|err| asset_io_error("复制实例文件失败", err))?;
                }
            }
        }
    }
    for (name, bytes) in files {
        write_atomic(&new.join(name), bytes)?;
    }
    Ok(())
}

fn read_binding(path: &Path) -> Result<Option<String>> {
    match fs::read_to_string(path.join("asset.txt")) {
        Ok(text) => Ok(Some(text.trim().to_owned()).filter(|id| !id.is_empty())),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(asset_io_error("读取实例绑定失败", err)),
    }
}

fn stage_removals(
    root: &Path,
    swaps: &mut Vec<RestoreSwap>,
    removed: &[&str],
    retained: &BTreeSet<&str>,
) -> Result<()> {
    let instances = root.join("instances");
    let mut candidates = BTreeSet::new();
    let mut deleted = BTreeSet::new();
    for id in removed {
        stage_restore(root, swaps, false, id, None)?;
        let name = safe_name(id);
        if let Some(asset_id) = read_binding(&instances.join(&name))? {
            if !retained.contains(asset_id.as_str()) {
                candidates.insert(asset_id);
            }
        }
        deleted.insert(name);
    }
    if candidates.is_empty() {
        return Ok(());
    }
    for entry in fs::read_dir(instances).map_err(|err| asset_io_error("读取实例目录失败", err))? {
        let entry = entry.map_err(|err| asset_io_error("读取实例目录项失败", err))?;
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if deleted.contains(name) || name.ends_with(".new") || name.ends_with(".old") {
            continue;
        }
        if let Some(asset_id) = read_binding(&entry.path())? {
            candidates.remove(&asset_id);
        }
    }
    for id in candidates {
        stage_restore(root, swaps, true, &id, None)?;
    }
    Ok(())
}

pub(super) fn restore_batch(data_dir: &str, items: &[RestoreItem<'_>], removed: &[&str]) -> Result<()> {
    if items.is_empty() && removed.is_empty() {
        return Ok(());
    }
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let root = &lock.root;
    let pending = root.join("restore.pending");
    let committed = root.join("restore.committed");
    let mut swaps = Vec::new();
    let result = (|| -> Result<()> {
        let mut assets = BTreeSet::new();
        for item in items {
            let asset_id = item.manifest.asset_id.as_str();
            if assets.insert(asset_id) {
                let manifest = serde_json::to_vec(&item.manifest).map_err(|_| MediaError::Other("自定义源清单序列化失败".into()))?;
                stage_restore(root, &mut swaps, true, asset_id, Some([
                    ("manifest.json", &manifest), ("package.bin", &item.package),
                ]))?;
            }
            let state = serde_json::to_vec(&item.state).map_err(|_| MediaError::Other("自定义源状态序列化失败".into()))?;
            stage_restore(root, &mut swaps, false, item.id, Some([
                ("state.json", &state), ("asset.txt", asset_id.as_bytes()),
            ]))?;
        }
        stage_removals(root, &mut swaps, removed, &assets)?;
        if swaps.is_empty() {
            return Ok(());
        }
        write_json(&pending, &swaps)?;
        for swap in &swaps {
            let (active, new, old) = swap.paths(root);
            if swap.existed {
                fs::rename(&active, &old).map_err(|err| asset_io_error("备份原同步目录失败", err))?;
            }
            if !swap.delete {
                fs::rename(&new, &active).map_err(|err| asset_io_error("切换同步目录失败", err))?;
            }
        }
        fs::rename(&pending, &committed).map_err(|err| asset_io_error("提交同步事务失败", err))
    })();
    if let Err(error) = result {
        finish_restore(root, &swaps, false).map_err(|rollback| MediaError::Other(format!("{error}；{rollback}")))?;
        if pending.try_exists().map_err(|err| asset_io_error("检查同步事务失败", err))? {
            fs::remove_file(pending).map_err(|err| asset_io_error("清理同步事务失败", err))?;
        }
        return Err(error);
    }
    // 提交后的备份清理失败由下次进入该目录时重试，不能把已提交的批次报告为失败。
    if !swaps.is_empty() && finish_restore(root, &swaps, true).is_ok() {
        let _ = fs::remove_file(committed);
    }
    Ok(())
}

/// Restore or clean up any interrupted asset directory transaction.
pub fn recover_assets(data_dir: &str) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    recover_assets_inner(data_dir)
}

/// Replace an asset as one directory transaction, so manifest and package
/// readers can only observe the old complete directory or the new one.
pub fn replace_asset(data_dir: &str, asset_id: &str, manifest: &AssetManifest, package: &[u8]) -> Result<()> {
    if manifest.asset_id != asset_id {
        return Err(store_error("资产 ID 与清单不匹配"));
    }
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let (active, new, old) = asset_transaction_paths(data_dir, asset_id);
    recover_asset_paths(&active, &new, &old)?;
    ensure_private_dir(&assets_dir(data_dir))?;
    let had_active = asset_directory_state(&active)?;

    let staged = (|| -> Result<()> {
        fs::create_dir(&new).map_err(|err| asset_io_error("创建资产暂存目录失败", err))?;
        ensure_private_dir(&new)?;
        if had_active {
            copy_asset_files(&active, &new)?;
        }
        write_atomic(&new.join("package.bin"), package)?;
        write_json(&new.join("manifest.json"), manifest)?;
        let previous = active.join("package.bin");
        if had_active && previous.exists() {
            fs::copy(&previous, new.join("package.prev"))
                .map_err(|err| asset_io_error("备份旧内容包失败", err))?;
        }
        Ok(())
    })();
    if let Err(err) = staged {
        return Err(asset_cleanup_error(err, &new));
    }

    if !had_active {
        if let Err(err) = fs::rename(&new, &active) {
            return Err(asset_cleanup_error(asset_io_error("提交新资产目录失败", err), &new));
        }
        return Ok(());
    }

    if let Err(err) = fs::rename(&active, &old) {
        return Err(asset_cleanup_error(asset_io_error("备份旧资产目录失败", err), &new));
    }
    if let Err(err) = fs::rename(&new, &active) {
        let commit_error = asset_io_error("切换新资产目录失败", err);
        if let Err(rollback) = fs::rename(&old, &active) {
            return Err(MediaError::Other(format!("{commit_error}；回滚旧资产目录失败：{rollback}")));
        }
        return Err(asset_cleanup_error(commit_error, &new));
    }

    // The commit is complete.  A cleanup failure is recoverable on the next
    // read/list and must not turn the successful commit into a reported failure.
    let _ = remove_asset_directory(&old);
    Ok(())
}

pub fn read_manifest(data_dir: &str, asset_id: &str) -> Result<AssetManifest> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    recover_asset_inner(data_dir, asset_id)?;
    read_json(&manifest_path(data_dir, asset_id))
}

pub fn write_manifest(data_dir: &str, manifest: &AssetManifest) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    write_json(&manifest_path(data_dir, &manifest.asset_id), manifest)
}

pub fn read_package(data_dir: &str, asset_id: &str) -> Result<Vec<u8>> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    recover_asset_inner(data_dir, asset_id)?;
    let path = package_path(data_dir, asset_id);
    let metadata = fs::metadata(&path).map_err(|_| MediaError::Custom {
        code: "ASSET_MISSING".into(),
        message: "本机没有这个自定义源的内容包（可能来自其他设备的配置同步）".into(),
        retryable: false,
    })?;
    if metadata.len() as usize > crate::custom::crypto::MAX_PLAIN_BYTES + crate::custom::crypto::HEADER_LEN + crate::custom::crypto::TAG_LEN {
        return Err(MediaError::Custom {
            code: "PACKAGE_TOO_LARGE".into(),
            message: "自定义源内容包超过大小上限".into(),
            retryable: false,
        });
    }
    fs::read(&path).map_err(|_| MediaError::Other("读取自定义源内容包失败".into()))
}

pub fn write_package(data_dir: &str, asset_id: &str, bytes: &[u8]) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let path = package_path(data_dir, asset_id);
    // 保留旧版本用于回滚；备份失败时不能替换当前包。
    let prev = asset_dir(data_dir, asset_id).join("package.prev");
    if path.exists() {
        fs::copy(&path, &prev).map_err(|err| asset_io_error("备份旧内容包失败", err))?;
    }
    write_atomic(&path, bytes)
}

pub fn has_asset(data_dir: &str, asset_id: &str) -> bool {
    let lock = store_lock(data_dir);
    let Ok(_guard) = lock.enter() else { return false };
    if recover_asset_inner(data_dir, asset_id).is_err() {
        return false;
    }
    manifest_path(data_dir, asset_id).exists() && package_path(data_dir, asset_id).exists()
}

pub fn list_assets(data_dir: &str) -> Result<Vec<AssetManifest>> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    recover_assets_inner(data_dir)?;
    let mut out = Vec::new();
    let dir = assets_dir(data_dir);
    let entries = match fs::read_dir(&dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(out),
        Err(err) => return Err(asset_io_error("读取资产根目录失败", err)),
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if name.ends_with(".new") || name.ends_with(".old") {
            continue;
        }
        if !entry.file_type().map(|kind| kind.is_dir()).unwrap_or(false) {
            continue;
        }
        let manifest = entry.path().join("manifest.json");
        if let Ok(text) = fs::read(&manifest) {
            if let Ok(item) = serde_json::from_slice::<AssetManifest>(&text) {
                out.push(item);
            }
        }
    }
    Ok(out)
}

pub fn remove_asset(data_dir: &str, asset_id: &str) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let (active, new, old) = asset_transaction_paths(data_dir, asset_id);
    // Remove transaction paths first so a cleanup error leaves the active
    // asset available for a later retry.
    for path in [&new, &old, &active] {
        remove_asset_directory(path)?;
    }
    Ok(())
}

pub fn asset_in_use(data_dir: &str, asset_id: &str) -> bool {
    let lock = store_lock(data_dir);
    let Ok(_guard) = lock.enter() else { return true };
    // 由调用方传入实例 id 列表检查更准确；这里只做磁盘状态文件扫描。
    let dir = instances_dir(data_dir);
    let Ok(entries) = fs::read_dir(dir) else { return false };
    for entry in entries.flatten() {
        let path = entry.path().join("asset.txt");
        if let Ok(text) = fs::read_to_string(path) {
            if text.trim() == asset_id {
                return true;
            }
        }
    }
    false
}

pub fn bind_instance_asset(data_dir: &str, instance_id: &str, asset_id: &str) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let dir = instance_dir(data_dir, instance_id);
    ensure_private_dir(&dir)?;
    write_atomic(&dir.join("asset.txt"), asset_id.as_bytes())
}

pub fn instance_asset_id(data_dir: &str, instance_id: &str) -> Option<String> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter().ok()?;
    fs::read_to_string(instance_dir(data_dir, instance_id).join("asset.txt"))
        .ok()
        .map(|text| text.trim().to_string())
        .filter(|text| !text.is_empty())
}

/// 实例的登记键：登录配置与删除入参来自同一应用配置，这里只做轻量归一；
/// Windows 路径大小写不敏感。
pub(crate) fn instance_key(data_dir: &str, instance_id: &str) -> (String, String) {
    let dir = data_dir.trim();
    #[cfg(windows)]
    let dir = dir.to_lowercase();
    (dir.to_string(), instance_id.trim().to_string())
}

/// 已删除实例名单：删除进行中或成功后，进程内残留的旧引擎收尾落盘
/// （Drop、并发刷新）不能再把刚删掉的实例目录重建回来。删除失败会撤销。
static DELETED_INSTANCES: Mutex<BTreeSet<(String, String)>> = Mutex::new(BTreeSet::new());

pub fn mark_instance_deleted(data_dir: &str, instance_id: &str) {
    DELETED_INSTANCES
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .insert(instance_key(data_dir, instance_id));
}

pub fn unmark_instance_deleted(data_dir: &str, instance_id: &str) {
    DELETED_INSTANCES
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .remove(&instance_key(data_dir, instance_id));
}

pub fn instance_deleted(data_dir: &str, instance_id: &str) -> bool {
    DELETED_INSTANCES
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .contains(&instance_key(data_dir, instance_id))
}

pub fn delete_instance(data_dir: &str, instance_id: &str) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let dir = instance_dir(data_dir, instance_id);
    if dir.exists() {
        remove_instance_dir(&dir)?;
    }
    Ok(())
}

/// Windows 上实例目录里的文件被句柄占用时（共享冲突等），remove_dir_all 会
/// 失败。调用方已先关掉本进程的在用引擎，这里再给脚本线程退出一点时间做
/// 有界重试；其它进程的占用重试也救不回来，超时后给出可操作的提示。
fn remove_instance_dir(dir: &Path) -> Result<()> {
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        match fs::remove_dir_all(dir) {
            Ok(()) => return Ok(()),
            Err(err) if is_busy_error(&err) => {
                if Instant::now() >= deadline {
                    return Err(MediaError::Other(format!(
                        "删除实例失败：文件被占用（{err}）。请先关闭其它打开同一数据目录的 DVPlayer 窗口后重试。"
                    )));
                }
                std::thread::sleep(Duration::from_millis(150));
            }
            Err(err) => return Err(MediaError::Other(format!("删除实例失败：{err}"))),
        }
    }
}

/// Windows 句柄未关的几种表现：32 共享冲突、5 拒绝访问、145 目录非空。
fn is_busy_error(err: &std::io::Error) -> bool {
    matches!(err.raw_os_error(), Some(32) | Some(5) | Some(145))
}

pub fn load_state(data_dir: &str, instance_id: &str) -> Result<InstanceState> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    let path = state_path(data_dir, instance_id);
    if !path.exists() {
        return Ok(InstanceState::default());
    }
    read_json(&path)
}

pub fn save_state(data_dir: &str, instance_id: &str, state: &InstanceState) -> Result<()> {
    let lock = store_lock(data_dir);
    let _guard = lock.enter()?;
    write_json(&state_path(data_dir, instance_id), state)
}

pub(super) fn flush_state(data_dir: &str, instance_id: &str, state: &Mutex<InstanceState>) -> Result<()> {
    if data_dir.trim().is_empty() {
        return Err(MediaError::Other("自定义源缺少数据目录".into()));
    }
    // 实例已删除：残留引擎的收尾落盘不再重建实例目录。脏标记不动，
    // 删除被撤销后下一次落盘还能补写。
    if instance_deleted(data_dir, instance_id) {
        return Ok(());
    }
    flush_with(state, |snapshot| {
        let bytes = serde_json::to_vec(&snapshot).map_err(|_| MediaError::Other("存储序列化失败".into()))?;
        // 序列化后立即释放共享的 KV，避免磁盘写入期间修改 KV 触发写时复制。
        drop(snapshot);
        let lock = store_lock(data_dir);
        let _guard = lock.enter()?;
        write_atomic(&state_path(data_dir, instance_id), &bytes)
    })
}

fn flush_with(state: &Mutex<InstanceState>, write: impl FnOnce(InstanceState) -> Result<()>) -> Result<()> {
    let gate = state.lock().unwrap_or_else(|p| p.into_inner()).flush_gate.clone();
    // 必须先排队再取快照，否则旧快照可能晚于新快照写回。
    let _writer = gate.lock().unwrap_or_else(|p| p.into_inner());
    let snapshot = {
        let mut current = state.lock().unwrap_or_else(|p| p.into_inner());
        if !current.dirty {
            return Ok(());
        }
        let snapshot = current.clone();
        current.dirty = false;
        snapshot
    };
    // 写入期间发生的新修改会重新置脏；成功时不能清掉它们。
    if let Err(err) = write(snapshot) {
        state.lock().unwrap_or_else(|p| p.into_inner()).dirty = true;
        return Err(err);
    }
    Ok(())
}

// —— 暂存 ——

pub fn create_stage(
    data_dir: &str,
    package: &[u8],
    manifest: &AssetManifest,
    input_name: &str,
    needs_key: bool,
) -> Result<StagingMeta> {
    cleanup_stages(data_dir);
    let mut nonce = [0u8; 12];
    getrandom::fill(&mut nonce).map_err(|_| MediaError::Other("随机源不可用".into()))?;
    let stage_id = format!("st-{}", base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(nonce));
    let dir = stage_dir(data_dir, &stage_id);
    ensure_private_dir(&dir)?;
    write_atomic(&dir.join("package.bin"), package)?;
    let meta = StagingMeta {
        stage_id: stage_id.clone(),
        manifest: manifest.clone(),
        created_at_ms: now_ms(),
        input_name: input_name.to_string(),
        needs_key,
        warehouse_parent: Vec::new(),
    };
    write_json(&dir.join("meta.json"), &meta)?;
    Ok(meta)
}

pub fn read_stage(data_dir: &str, stage_id: &str) -> Result<(StagingMeta, Vec<u8>)> {
    let dir = stage_dir(data_dir, stage_id);
    let meta: StagingMeta = read_json(&dir.join("meta.json"))?;
    let package = fs::read(dir.join("package.bin"))
        .map_err(|_| MediaError::Other("暂存包不存在或已过期".into()))?;
    Ok((meta, package))
}

pub fn write_stage_meta(data_dir: &str, meta: &StagingMeta) -> Result<()> {
    let dir = stage_dir(data_dir, &meta.stage_id);
    write_json(&dir.join("meta.json"), meta)
}

pub fn delete_stage(data_dir: &str, stage_id: &str) {
    let dir = stage_dir(data_dir, stage_id);
    if dir.exists() {
        let _ = fs::remove_dir_all(dir);
    }
}

pub fn cleanup_stages(data_dir: &str) {
    let dir = staging_dir(data_dir);
    let Ok(entries) = fs::read_dir(&dir) else { return };
    let now = now_ms();
    for entry in entries.flatten() {
        let path = entry.path();
        let meta_path = path.join("meta.json");
        let keep = fs::read(&meta_path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<StagingMeta>(&bytes).ok())
            .map(|meta| now.saturating_sub(meta.created_at_ms) < STAGE_TTL_MS)
            .unwrap_or(false);
        if !keep {
            let _ = fs::remove_dir_all(&path);
        }
    }
}

/// 从 manifest 的权限/域名生成运行时策略所需主机列表。
pub fn manifest_hosts(manifest: &AssetManifest) -> Vec<String> {
    let mut out = manifest.allowed_hosts.clone();
    for domain in &manifest.permissions.domains {
        if !out.iter().any(|item| item.eq_ignore_ascii_case(domain)) {
            out.push(domain.clone());
        }
    }
    out
}

/// 从默认值 + 保存值里挑出字符串/数值设置（给脚本 ctx.settings）。
pub fn settings_json(instance: &InstanceState, fields: &[SettingsField]) -> Value {
    let merged = instance.merged_settings(fields);
    serde_json::to_value(merged).unwrap_or(Value::Null)
}

/// 取 manifest 里可用于 UI 的非敏感展示摘要（不包含订阅原址 / 密钥）。
pub fn public_manifest(manifest: &AssetManifest) -> Value {
    let mut out = serde_json::json!({
        "assetId": manifest.asset_id,
        "format": manifest.format,
        "displayName": manifest.display_name,
        "version": manifest.version,
        "author": manifest.author,
        "definitionId": manifest.definition_id,
        "api": manifest.api,
        "schema": manifest.schema,
        "revision": manifest.revision,
        "features": manifest.features,
        "containerVersion": manifest.container_version,
        "requires": manifest.requires,
        "allowHttpDeclared": manifest.allow_http_declared,
        "permissions": manifest.permissions,
        "fingerprint": manifest.fingerprint,
        "encrypted": manifest.encrypted,
        "signaturePresent": manifest.signature_present,
        "trust": manifest.trust,
        "settingsFields": manifest.settings_fields,
        "allowedHosts": manifest.allowed_hosts,
        "fetchedAtMs": manifest.fetched_at_ms,
        "etag": manifest.etag,
        "lastModified": manifest.last_modified,
    });
    if let Some(icon) = &manifest.icon_png {
        out["iconPng"] = Value::String(icon.clone());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn store_counts_utf8_bytes_after_reload_replacement_and_removal() {
        let mut state: InstanceState = serde_json::from_str(r#"{"store":{"键":"值"}}"#).unwrap();
        let key = "é".repeat(512);
        let available = MAX_STORE_BYTES - key.len() - "键值".len();
        state.store_set(key.clone(), "x".repeat(available)).unwrap();
        state.dirty = false;
        assert!(matches!(
            state.store_set("键".into(), "值!".into()),
            Err(MediaError::Custom { code, .. }) if code == "STORE_LIMIT"
        ));
        assert_eq!(state.store["键"], "值");
        assert!(state.store_set("a".into(), String::new()).is_err());
        state.store_set("键".into(), "值".into()).unwrap();
        state.store_remove("missing");
        assert!(!state.dirty);

        state.store_set("键".into(), String::new()).unwrap();
        state.store_set("abc".into(), String::new()).unwrap();
        state.store_remove(&key);
        assert!(state.store_set(format!("{key}a"), String::new()).is_err());
        state.store_set("z".into(), "x".repeat(MAX_STORE_BYTES - 7)).unwrap();
        assert!(state.store_set("z".into(), "x".repeat(MAX_STORE_BYTES - 6)).is_err());
    }

    #[test]
    fn concurrent_flush_preserves_new_changes_and_orders_snapshots() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path().to_str().unwrap();
        let state = Mutex::new(InstanceState::default());
        state.lock().unwrap().store_set("k".into(), "old".into()).unwrap();
        std::thread::scope(|scope| {
            flush_with(&state, |snapshot| {
                let mut live = state.try_lock().expect("write must not hold the state lock");
                live.store_set("k".into(), "new".into())?;
                drop(live);
                assert_eq!(snapshot.store["k"], "old");
                assert!(snapshot.flush_gate.try_lock().is_err());
                scope.spawn(|| flush_state(dir, "shared", &state).unwrap());
                save_state(dir, "shared", &snapshot)
            }).unwrap();
        });
        let saved = load_state(dir, "shared").unwrap();
        assert_eq!(saved.store["k"], "new");
        assert!(!state.lock().unwrap().dirty);
        let json: Value = read_json(&state_path(dir, "shared")).unwrap();
        assert_eq!(json["store"], serde_json::json!({"k": "new"}));
        assert!(json.get("flushGate").is_none());
    }

    fn test_manifest(asset_id: &str, version: &str) -> AssetManifest {
        AssetManifest {
            asset_id: asset_id.to_string(),
            version: version.to_string(),
            ..Default::default()
        }
    }

    fn stage_package(data_dir: &str, asset_id: &str, manifest: &AssetManifest, package: &[u8]) {
        let (_, new, _) = asset_transaction_paths(data_dir, asset_id);
        fs::create_dir(&new).unwrap();
        fs::write(new.join("package.bin"), package).unwrap();
        write_json(&new.join("manifest.json"), manifest).unwrap();
    }

    #[test]
    fn replace_asset_roundtrip_preserves_prev_and_unrelated_files() {
        let temp = tempfile::tempdir().unwrap();
        let data_dir = temp.path().to_string_lossy().to_string();
        let asset_id = "roundtrip";
        replace_asset(&data_dir, asset_id, &test_manifest(asset_id, "1"), b"one").unwrap();
        let active = asset_dir(&data_dir, asset_id);
        fs::write(active.join("keep.txt"), b"keep").unwrap();

        replace_asset(&data_dir, asset_id, &test_manifest(asset_id, "2"), b"two").unwrap();

        assert_eq!(read_package(&data_dir, asset_id).unwrap(), b"two");
        assert_eq!(read_manifest(&data_dir, asset_id).unwrap().version, "2");
        assert_eq!(fs::read(active.join("package.prev")).unwrap(), b"one");
        assert_eq!(fs::read(active.join("keep.txt")).unwrap(), b"keep");
    }

    #[test]
    fn interrupted_restore_recovers_all_assets_as_one_batch() {
        for committed in [false, true] {
            let temp = tempfile::tempdir().unwrap();
            let dir = temp.path().to_str().unwrap();
            let root = assets_dir(dir).parent().unwrap().to_owned();
            let mut swaps = Vec::new();
            for id in ["first", "second"] {
                replace_asset(dir, id, &test_manifest(id, "1"), b"v1").unwrap();
                let swap = RestoreSwap { asset: true, name: id.to_string(), existed: true, delete: false };
                swaps.push(swap);
            }
            for swap in &swaps {
                let (active, new, old) = swap.paths(&root);
                stage_package(dir, &swap.name, &test_manifest(&swap.name, "2"), b"v2");
                fs::rename(active.clone(), old).unwrap();
                fs::rename(new, active).unwrap();
            }
            let journal = if committed { "restore.committed" } else { "restore.pending" };
            write_json(&root.join(journal), &swaps).unwrap();
            let expected = if committed { b"v2" } else { b"v1" };
            assert_eq!(read_package(dir, "second").unwrap(), expected);
            assert_eq!(read_package(dir, "first").unwrap(), expected);
            assert!(!root.join(journal).exists());
        }
    }

    #[test]
    fn interrupted_uncommitted_swap_restores_old_package() {
        let temp = tempfile::tempdir().unwrap();
        let data_dir = temp.path().to_string_lossy().to_string();
        let asset_id = "interrupted";
        replace_asset(&data_dir, asset_id, &test_manifest(asset_id, "1"), b"old").unwrap();
        let (active, new, old) = asset_transaction_paths(&data_dir, asset_id);
        stage_package(&data_dir, asset_id, &test_manifest(asset_id, "2"), b"new");
        fs::rename(&active, &old).unwrap();

        assert_eq!(read_package(&data_dir, asset_id).unwrap(), b"old");
        assert!(active.is_dir());
        assert!(!new.exists());
        assert!(!old.exists());
    }

    #[test]
    fn completed_swap_keeps_new_package_and_cleans_backup() {
        let temp = tempfile::tempdir().unwrap();
        let data_dir = temp.path().to_string_lossy().to_string();
        let asset_id = "completed";
        replace_asset(&data_dir, asset_id, &test_manifest(asset_id, "1"), b"old").unwrap();
        let (active, new, old) = asset_transaction_paths(&data_dir, asset_id);
        stage_package(&data_dir, asset_id, &test_manifest(asset_id, "2"), b"new");
        fs::rename(&active, &old).unwrap();
        fs::rename(&new, &active).unwrap();

        assert_eq!(read_package(&data_dir, asset_id).unwrap(), b"new");
        assert!(!old.exists());
    }

    #[test]
    fn write_package_backup_failure_leaves_live_package_unchanged() {
        let temp = tempfile::tempdir().unwrap();
        let data_dir = temp.path().to_string_lossy().to_string();
        let asset_id = "backup-failure";
        let active = asset_dir(&data_dir, asset_id);
        ensure_private_dir(&active).unwrap();
        let package = package_path(&data_dir, asset_id);
        fs::write(&package, b"old").unwrap();
        fs::create_dir(active.join("package.prev")).unwrap();

        assert!(write_package(&data_dir, asset_id, b"new").is_err());
        assert_eq!(fs::read(package).unwrap(), b"old");
    }

    #[cfg(unix)]
    #[test]
    fn list_assets_reports_transaction_recovery_errors() {
        let temp = tempfile::tempdir().unwrap();
        let data_dir = temp.path().to_string_lossy().to_string();
        let asset_id = "list-error";
        replace_asset(&data_dir, asset_id, &test_manifest(asset_id, "1"), b"one").unwrap();
        let link = assets_dir(&data_dir).join("broken-link");
        std::os::unix::fs::symlink("missing", &link).unwrap();

        assert!(list_assets(&data_dir).is_err());
        fs::remove_file(&link).unwrap();
        assert_eq!(list_assets(&data_dir).unwrap().len(), 1);
    }
}
