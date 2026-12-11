//! WebDAV 配置同步核心。
//!
//! 本模块只做纯 Rust 逻辑：加密包、合并、WebDAV 客户端、本机状态与备份。
//! 三端 UI / FFI 不在本阶段；对外入口是 [`call`]（JSON 进、JSON 出），
//! 语义对应设计文档 §7.2 的 op。平台负责把本机配置映射成「分区快照」，
//! 本模块只处理 `kind/rev/items/id/deleted`，分区 `data` 对它不透明。
//!
//! 线程模型：`sync` 是阻塞调用，未来 FFI 层必须放到后台线程。本模块不持有
//! 任何跨请求的全局 Mutex；网络和磁盘 I/O 都在锁外。`call` 只用一个
//! `AtomicBool` 做单飞，避免同一进程内两路同步同时写远端。
//!
//! **单实例契约（FFI/平台侧必须保证）**：同一 dataDir 同一时刻至多一个进程
//! 打开。`SYNC_BUSY` 是进程内闩，挡不住跨进程并发：磁盘层靠 `state::write_atomic`
//! 的唯一临时文件 + 原子 rename 保证并发写只产生「某一次完整写入」（混字节
//! 损坏已消除，状态互相覆盖退化为 last-writer-wins）；远端侧靠 ETag 条件写 +
//! 写后读回校验发现并发覆盖（412 → 重新合并）。接线时不得让多进程共用
//! dataDir。

pub mod crypto;
pub mod http;
pub mod merge;
pub mod package;
pub mod progress;
pub mod state;
pub mod webdav;

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};

use crypto::{Keys, KdfParams};
use http::BasicAuth;
use merge::{MergeInput, Rev, Section};
use package::{
    decode_envelope, encode_envelope, header_aad, sha256_hex, Manifest, PlainPackage, Writer,
    HARD_MAX_PACKAGE_BYTES, MAX_MANIFEST_BYTES,
};
use state::{ItemState, PendingSync, SectionState, StateStore, SyncState};
use webdav::{EtagMode, PutCondition, WebDavClient, BLOBS_DIR, MANIFEST_REL};
use zeroize::Zeroizing;

/// 一次同步尝试（attempt）的逻辑请求预算；HTTP 层内部重试与匿名→带凭据重试
/// 同样计入。注意口径：`sync` 遇 CONFLICT 最多重试 3 次，每次重试重建客户端
/// 与预算，因此一次同步最坏共 3×12=36 个请求；「一次同步 ≤12」只对单次尝试
/// 成立，FFI/文档不得按全程 12 表述。
pub const MAX_SYNC_REQUESTS: usize = 12;
pub const MIN_SYNC_INTERVAL_MS: i64 = 60_000;
const MAX_ATTEMPTS: usize = 3;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ErrorCode {
    Ok,
    NoChanges,
    NotConfigured,
    WrongPassphrase,
    InvalidPassphrase,
    RemoteCorrupt,
    RemoteRollback,
    RemoteMissing,
    AuthFailed,
    TlsError,
    Unreachable,
    RateLimited,
    NoSpace,
    Conflict,
    LocalDegraded,
    TooLarge,
    UnsupportedVersion,
    Internal,
    Busy,
    RequestBudget,
    RemoteExists,
    UnsafeUrl,
    InvalidArgument,
}

impl ErrorCode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Ok => "OK",
            Self::NoChanges => "NO_CHANGES",
            Self::NotConfigured => "NOT_CONFIGURED",
            Self::WrongPassphrase => "WRONG_PASSPHRASE",
            Self::InvalidPassphrase => "INVALID_PASSPHRASE",
            Self::RemoteCorrupt => "REMOTE_CORRUPT",
            Self::RemoteRollback => "REMOTE_ROLLBACK",
            Self::RemoteMissing => "REMOTE_MISSING",
            Self::AuthFailed => "AUTH_FAILED",
            Self::TlsError => "TLS_ERROR",
            Self::Unreachable => "UNREACHABLE",
            Self::RateLimited => "RATE_LIMITED",
            Self::NoSpace => "NO_SPACE",
            Self::Conflict => "CONFLICT",
            Self::LocalDegraded => "LOCAL_DEGRADED",
            Self::TooLarge => "TOO_LARGE",
            Self::UnsupportedVersion => "UNSUPPORTED_VERSION",
            Self::Internal => "INTERNAL",
            Self::Busy => "SYNC_BUSY",
            Self::RequestBudget => "REQUEST_BUDGET",
            Self::RemoteExists => "REMOTE_EXISTS",
            Self::UnsafeUrl => "UNSAFE_URL",
            Self::InvalidArgument => "INVALID_ARGUMENT",
        }
    }
}

#[derive(Clone, Debug)]
pub struct SyncError {
    pub code: ErrorCode,
    pub message: String,
    pub retry_after_ms: Option<u64>,
    /// 网络错误可重试；重定向拒绝、鉴权失败、格式错误不可重试。
    pub retryable: bool,
}

impl SyncError {
    pub fn new(code: ErrorCode, message: impl Into<String>) -> Self {
        Self { code, message: message.into(), retry_after_ms: None, retryable: true }
    }

    pub fn non_retryable(mut self) -> Self {
        self.retryable = false;
        self
    }

    pub fn with_retry(mut self, retry_after_ms: u64) -> Self {
        self.retry_after_ms = Some(retry_after_ms);
        self
    }

    pub fn not_configured(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::NotConfigured, message)
    }

    pub fn invalid_argument(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::InvalidArgument, message)
    }

    pub fn remote_corrupt(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::RemoteCorrupt, message)
    }

    pub fn internal(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::Internal, message)
    }

    pub fn too_large(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::TooLarge, message)
    }

    pub fn rate_limited(message: impl Into<String>, retry_after_ms: u64) -> Self {
        Self::new(ErrorCode::RateLimited, message).with_retry(retry_after_ms)
    }
}

impl std::fmt::Display for SyncError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.code.as_str(), self.message)
    }
}

impl std::error::Error for SyncError {}

pub type Result<T, E = SyncError> = std::result::Result<T, E>;

// —— 入参 / 出参 ——

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct RemoteInput {
    pub base_url: String,
    pub username: String,
    /// WebDAV 密码：zeroize 包装类型，Drop 时清零；派生 Debug 只会输出
    /// 包装类型的脱敏形式，不含明文。
    pub password: Zeroizing<String>,
    pub allow_http: bool,
    pub allow_self_signed: bool,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct DeviceInput {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub app_version: String,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SyncRequest {
    pub remote: RemoteInput,
    /// 同步口令：Zeroizing 包装，Drop 时清零（输入侧 zeroize）。
    pub passphrase: Zeroizing<String>,
    pub device: DeviceInput,
    /// `auto` / `manual` / `merge` / `init` / `push` / `pull`
    pub mode: String,
    /// 首次合并：`merge`（默认）/ `local` / `remote`
    pub first_sync: String,
    pub sections: BTreeMap<String, Value>,
    pub supported_keys: BTreeMap<String, Vec<String>>,
    pub clocks: BTreeMap<String, Rev>,
    /// 平台报告解析失败的分区；非空时拒绝任何网络操作。
    pub degraded: Vec<String>,
    pub allow_rollback: bool,
    /// 本次只处理这些分区；空 = 全部（旧行为）。
    ///
    /// 未列出的分区：不提交本机数据、不写墓碑、合并结果保留远端原样，
    /// 平台也只在勾选时应用它们。
    #[serde(default)]
    pub enabled_sections: Vec<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RemoteState {
    pub epoch: u64,
    pub etag: String,
    pub etag_mode: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncOutcome {
    /// `noChanges` / `initialized` / `merged` / `pulled` / `pushed`
    pub status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub package: Option<Value>,
    pub applied: Vec<String>,
    pub changed: Vec<String>,
    pub conflicts: Vec<String>,
    pub warnings: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub backup: Option<String>,
    pub package_id: String,
    pub pending: bool,
    pub remote: RemoteState,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ConfigurePayload {
    base_url: Option<String>,
    username: Option<String>,
    allow_http: Option<bool>,
    allow_self_signed: Option<bool>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct TestPayload {
    remote: RemoteInput,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct CommitPayload {
    package_id: String,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct BackupListPayload {
    scope: String,
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct BackupRestorePayload {
    scope: String,
    id: String,
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct PassphraseChangePayload {
    /// 旧口令：Zeroizing 包装，Drop 时清零。
    old: Zeroizing<String>,
    /// 新口令：Zeroizing 包装，Drop 时清零。
    new: Zeroizing<String>,
    remote: RemoteInput,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct ResetPayload {
    drop_backups: bool,
}

// —— 全局数据目录与单飞 ——

static CONFIG_DIR: Mutex<Option<PathBuf>> = Mutex::new(None);
static SYNC_BUSY: AtomicBool = AtomicBool::new(false);

struct SyncGate;

impl SyncGate {
    fn acquire() -> Result<Self> {
        if SYNC_BUSY
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            return Err(SyncError::new(ErrorCode::Busy, "已有同步正在进行"));
        }
        Ok(Self)
    }
}

impl Drop for SyncGate {
    fn drop(&mut self) {
        SYNC_BUSY.store(false, Ordering::Release);
    }
}

fn set_config_dir(dir: &Path) {
    if let Ok(mut guard) = CONFIG_DIR.lock() {
        *guard = Some(dir.to_owned());
    }
}

fn config_dir() -> Option<PathBuf> {
    CONFIG_DIR.lock().ok().and_then(|guard| guard.clone())
}

fn resolve_data_dir(payload: &Value) -> Result<PathBuf> {
    if let Some(dir) = payload
        .get("dataDir")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|dir| !dir.is_empty())
    {
        let path = PathBuf::from(dir);
        set_config_dir(&path);
        return Ok(path);
    }
    config_dir().ok_or_else(|| SyncError::not_configured("未设置同步数据目录"))
}

// —— 引擎 ——

pub struct Engine {
    store: StateStore,
}

impl Engine {
    pub fn open(data_dir: &Path) -> Result<Self> {
        Ok(Self { store: StateStore::open(data_dir)? })
    }

    pub fn state(&self) -> &SyncState {
        self.store.data()
    }

    pub fn configure(&mut self, payload: ConfigurePayload) -> Result<Value> {
        if let Some(base_url) = payload.base_url {
            self.store.data_mut().remote.base_url = base_url.trim().trim_end_matches('/').to_owned();
        }
        if let Some(username) = payload.username {
            self.store.data_mut().remote.username = username;
        }
        if let Some(allow_http) = payload.allow_http {
            self.store.data_mut().remote.allow_http = allow_http;
        }
        if let Some(allow_self_signed) = payload.allow_self_signed {
            self.store.data_mut().remote.allow_self_signed = allow_self_signed;
        }
        self.store.persist()?;
        Ok(json!({
            "configured": self.store.data().remote.is_configured(),
            "deviceId": self.store.data().device_id,
        }))
    }

    pub fn status(&self) -> Value {
        let data = self.store.data();
        json!({
            "configured": data.remote.is_configured(),
            "deviceId": data.device_id,
            "lastSyncAtMs": data.last_sync_at_ms,
            "lastResult": data.last_result,
            "pendingApply": data.pending.is_some(),
            "etagMode": data.etag_mode,
            "remoteEpoch": data.last_epoch,
            "backupCount": state::list_backups(&self.store).len(),
        })
    }

    pub fn sync(&mut self, request: SyncRequest) -> Result<SyncOutcome> {
        let mode = normalize_mode(&request.mode)?;
        let now = state::now_ms();
        let data = self.store.data();
        if matches!(mode, "auto" | "manual")
            && data.last_sync_at_ms > 0
            && now.saturating_sub(data.last_sync_at_ms) < MIN_SYNC_INTERVAL_MS
        {
            let wait = MIN_SYNC_INTERVAL_MS - now.saturating_sub(data.last_sync_at_ms);
            return Err(SyncError::rate_limited("同步间隔过短", wait as u64));
        }
        if !request.degraded.is_empty() {
            return Err(SyncError::new(
                ErrorCode::LocalDegraded,
                "本机配置读取失败，已暂停同步以保护远端数据",
            ));
        }
        // 口令先按长度/NFC 校验，避免无效输入触发网络请求。
        crypto::normalize_passphrase(&request.passphrase)?;
        let remote = resolve_remote(data, &request.remote)?;
        let base = WebDavClient::normalize_base(&remote.base_url, remote.allow_http)?;

        let device = DeviceInput {
            id: if request.device.id.is_empty() {
                data.device_id.clone()
            } else {
                sanitize_token(&request.device.id, 64)
            },
            name: sanitize_text(&request.device.name, 128),
            platform: sanitize_token(&request.device.platform, 32),
            app_version: sanitize_token(&request.device.app_version, 32),
        };
        if device.id.is_empty() {
            return Err(SyncError::internal("设备 id 为空"));
        }
        let enabled = enabled_set(&request.enabled_sections);
        let local_sections = filter_sections(&request.sections, &enabled);
        let (local, local_changed) = prepare_local(
            &local_sections,
            &request.clocks,
            self.store.data(),
            &device.id,
            now,
        );

        let mut last_error: Option<SyncError> = None;
        for attempt in 0..MAX_ATTEMPTS {
            let auth = BasicAuth::new(&remote.username, &remote.password);
            let etag_mode = EtagMode::from_str(&self.store.data().etag_mode_or("strong"));
            let mut client = WebDavClient::new(
                base.clone(),
                auth,
                etag_mode,
                remote.allow_self_signed,
                http::RequestBudget::new(MAX_SYNC_REQUESTS),
            )?;
            let result = self.sync_attempt(
                &mut client,
                &request,
                &device,
                &local,
                &local_changed,
                mode,
                now,
                &enabled,
            );
            match result {
                Ok(outcome) => return Ok(outcome),
                Err(error) if error.code == ErrorCode::Conflict && attempt + 1 < MAX_ATTEMPTS => {
                    last_error = Some(error);
                    continue;
                }
                Err(error) => return Err(error),
            }
        }
        Err(last_error.unwrap_or_else(|| SyncError::new(ErrorCode::Conflict, "同步冲突未解决")))
    }

    #[allow(clippy::too_many_arguments)]
    fn sync_attempt(
        &mut self,
        client: &mut WebDavClient,
        request: &SyncRequest,
        device: &DeviceInput,
        local: &BTreeMap<String, Section>,
        local_changed: &[String],
        mode: &str,
        now: i64,
        enabled: &Option<std::collections::BTreeSet<String>>,
    ) -> Result<SyncOutcome> {
        let state = self.store.data().clone();
        let mut warnings = Vec::new();

        let manifest_file = client.get_optional(MANIFEST_REL, MAX_MANIFEST_BYTES)?;
        let (keys, kdf, remote_snapshot) = match manifest_file {
            Some(file) => {
                let manifest = Manifest::from_json(&file.body)?;
                if mode == "init" {
                    return Err(SyncError::new(
                        ErrorCode::RemoteExists,
                        "远端已有同步数据，请选择合并或覆盖",
                    ));
                }
                if manifest.epoch < state.last_epoch && state.last_epoch > 0 && !request.allow_rollback
                {
                    return Err(SyncError::new(
                        ErrorCode::RemoteRollback,
                        "远端数据比本机记录旧，可能被回滚",
                    ));
                }
                let keys = crypto::derive_keys(&manifest.kdf, &request.passphrase)?;
                let check = manifest.check_bytes()?;
                if !keys.check_matches(&check) {
                    return Err(SyncError::new(
                        ErrorCode::WrongPassphrase,
                        "同步口令不正确，远端数据没有被修改",
                    ));
                }
                let snapshot = read_remote_snapshot(client, &keys, &file, manifest)?;
                (keys, snapshot.manifest.kdf.clone(), Some(snapshot))
            }
            None => {
                if mode == "init" && state.last_epoch > 0 {
                    // 远端 manifest 被删了：允许 init 重新初始化。
                }
                if mode == "pull" {
                    return Err(SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"));
                }
                if state.last_epoch > 0 && !matches!(mode, "init" | "push") {
                    return Err(SyncError::new(
                        ErrorCode::RemoteMissing,
                        "远端同步数据不见了；确认后可重新上传",
                    ));
                }
                let params = KdfParams::new(crypto::random_salt()?);
                let keys = crypto::derive_keys(&params, &request.passphrase)?;
                (keys, params, None)
            }
        };

        let last = match load_last_sections(&self.store, &keys) {
            Ok(sections) => sections,
            Err(_) => {
                warnings.push("lastPackageUnreadable".to_owned());
                None
            }
        };
        let remote_sections = remote_snapshot
            .as_ref()
            .map(|snapshot| sections_from_package(&snapshot.package))
            .unwrap_or_default();

        let prefer_remote_values = state.sections.is_empty() && request.first_sync != "local";
        let (merged, conflicts, merge_warnings) = match mode {
            "pull" => (remote_sections.clone(), Vec::new(), Vec::new()),
            "push" => (
                push_merge(
                    local,
                    &remote_sections,
                    last.as_ref(),
                    &request.supported_keys,
                    &device.id,
                    now,
                ),
                Vec::new(),
                Vec::new(),
            ),
            "init" => (local.clone(), Vec::new(), Vec::new()),
            _ => {
                let output = merge::merge(MergeInput {
                    local,
                    remote: &remote_sections,
                    last: last.as_ref(),
                    supported_keys: &request.supported_keys,
                    prefer_remote_values,
                    now_ms: now,
                });
                (output.sections, output.conflicts, output.warnings)
            }
        };
        warnings.extend(merge_warnings);
        let mut applied = Vec::new();
        let mut changed = Vec::new();
        for (name, section) in &merged {
            if !section_enabled(enabled, name) {
                continue;
            }
            if local
                .get(name)
                .is_none_or(|local| local.payload_view() != section.payload_view())
            {
                applied.push(name.clone());
            }
            if remote_sections
                .get(name)
                .is_none_or(|remote| remote.payload_view() != section.payload_view())
            {
                changed.push(name.clone());
            }
        }

        let remote_same = remote_snapshot
            .as_ref()
            .is_some_and(|_| sections_payload(&remote_sections) == sections_payload(&merged));
        let no_changes = remote_snapshot.is_some()
            && remote_same
            && local_changed.is_empty()
            // 远端没变不代表本机不用应用：`applied` 非空说明远端内容还没落到本机。
            // 少了这一条，B 端在 A 端只改值分区时会拿到 noChanges + package=None，
            // 远端变化被静默跳过。
            && applied.is_empty()
            && !state.sections.is_empty();

        if no_changes {
            let snapshot = remote_snapshot
                .ok_or_else(|| SyncError::internal("远端快照缺失"))?;
            let mut store = self.store.clone_data();
            store.last_epoch = snapshot.manifest.epoch;
            store.last_etag = snapshot.etag.clone();
            store.last_manifest_sha256 = snapshot.manifest_sha.clone();
            store.last_sync_at_ms = now;
            store.last_result = "noChanges".to_owned();
            store.etag_mode = client.etag_mode.as_str().to_owned();
            self.store.replace(store)?;
            return Ok(SyncOutcome {
                status: "noChanges".to_owned(),
                package: None,
                applied,
                changed,
                conflicts,
                warnings,
                backup: None,
                package_id: String::new(),
                pending: false,
                remote: RemoteState {
                    epoch: snapshot.manifest.epoch,
                    etag: snapshot.etag,
                    etag_mode: client.etag_mode.as_str().to_owned(),
                },
            });
        }

        let writer = Writer {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            app_version: device.app_version.clone(),
        };
        let sections_json = sections_to_payload(&merged);

        // 远端没有变化、只是本机需要拉取/应用：不写远端，只落 pending。
        if remote_snapshot.is_some() && remote_same {
            let snapshot = remote_snapshot
                .ok_or_else(|| SyncError::internal("远端快照缺失"))?;
            let mut package = PlainPackage::new(
                snapshot.manifest.epoch,
                writer,
                now,
                sections_json,
            );
            package.seal()?;
            let plain = package.to_json()?;
            let aad = header_aad(snapshot.manifest.epoch);
            let (nonce, ciphertext) = crypto::encrypt(&keys, &aad, &plain)?;
            let envelope = encode_envelope(snapshot.manifest.epoch, &nonce, &ciphertext);
            state::write_atomic(&self.store.pending_package_path(), &envelope)?;

            let pending = PendingSync {
                package_id: package.package_id.clone(),
                epoch: snapshot.manifest.epoch,
                etag: snapshot.etag.clone(),
                manifest_sha256: snapshot.manifest_sha.clone(),
                remote_epoch: snapshot.manifest.epoch,
                at_ms: now,
                sections: section_states(&merged),
            };
            let mut store = self.store.clone_data();
            store.last_epoch = snapshot.manifest.epoch;
            store.last_etag = snapshot.etag.clone();
            store.last_manifest_sha256 = snapshot.manifest_sha.clone();
            store.last_sync_at_ms = now;
            store.last_result = if mode == "pull" { "pulled" } else { "merged" }.to_owned();
            store.etag_mode = client.etag_mode.as_str().to_owned();
            store.pending = Some(pending);
            self.store.replace(store)?;

            return Ok(SyncOutcome {
                status: if mode == "pull" { "pulled" } else { "merged" }.to_owned(),
                package: Some(serde_json::to_value(&package).map_err(|_| SyncError::internal("package json"))?),
                applied,
                changed,
                conflicts,
                warnings,
                backup: None,
                package_id: package.package_id,
                pending: true,
                remote: RemoteState {
                    epoch: snapshot.manifest.epoch,
                    etag: snapshot.etag,
                    etag_mode: client.etag_mode.as_str().to_owned(),
                },
            });
        }

        let previous_epoch = remote_snapshot.as_ref().map(|snapshot| snapshot.manifest.epoch).unwrap_or(0);
        let new_epoch = state.last_epoch.max(previous_epoch).saturating_add(1).max(1);
        let mut package = PlainPackage::new(new_epoch, writer, now, sections_json);
        package.seal()?;
        let plain = package.to_json()?;
        let aad = header_aad(new_epoch);
        let (nonce, ciphertext) = crypto::encrypt(&keys, &aad, &plain)?;
        let envelope = encode_envelope(new_epoch, &nonce, &ciphertext);
        let blob_hash = sha256_hex(&envelope);
        let manifest = Manifest::new(
            new_epoch,
            kdf.clone(),
            keys.check_bytes(),
            &blob_hash,
            envelope.len() as u64,
        );
        let manifest_bytes = manifest.to_json();

        // 先把手头这份远端包留成本地备份，再覆盖。备份失败就中止，绝不在
        // 没有恢复路径的情况下覆盖远端。
        let backup = if let Some(snapshot) = &remote_snapshot {
            Some(state::save_backup(
                &self.store,
                &snapshot.package.writer,
                &snapshot.manifest.kdf,
                &snapshot.manifest.check_bytes()?,
                &snapshot.envelope,
            )?)
        } else {
            None
        };

        let blob_rel = blob_rel(&blob_hash);
        let blob_result = client.put_with_dirs(
            &blob_rel,
            &envelope,
            PutCondition::None,
            true,
        )?;
        match blob_result.status {
            200 | 201 | 204 => {}
            401 | 403 => {
                return Err(SyncError::new(ErrorCode::AuthFailed, "没有写入权限"));
            }
            507 => return Err(SyncError::new(ErrorCode::NoSpace, "远端空间不足")),
            status => {
                return Err(SyncError::new(
                    ErrorCode::Unreachable,
                    format!("写入同步包失败（HTTP {status}）"),
                ));
            }
        }

        let condition = manifest_condition(client, remote_snapshot.as_ref().map(|s| s.etag.as_str()));
        let mut put = client.put_with_dirs(MANIFEST_REL, &manifest_bytes, condition.clone(), false)?;
        if matches!(put.status, 400 | 405 | 428 | 501) && matches!(condition, PutCondition::IfMatch(_) | PutCondition::IfNoneMatchStar)
        {
            // 服务器不支持/拒绝条件写：退到 verify 模式，无条件写 + 读回。
            client.etag_mode = EtagMode::Verify;
            put = client.put_with_dirs(MANIFEST_REL, &manifest_bytes, PutCondition::None, false)?;
        }
        match put.status {
            200 | 201 | 204 => {}
            412 => {
                return Err(SyncError::new(
                    ErrorCode::Conflict,
                    "远端数据已被其他设备更新，正在重新合并",
                ));
            }
            401 | 403 => {
                return Err(SyncError::new(ErrorCode::AuthFailed, "没有写入权限"));
            }
            507 => return Err(SyncError::new(ErrorCode::NoSpace, "远端空间不足")),
            status => {
                return Err(SyncError::new(
                    ErrorCode::Unreachable,
                    format!("写入 manifest 失败（HTTP {status}）"),
                ));
            }
        }

        let readback = client.get(MANIFEST_REL, MAX_MANIFEST_BYTES)?;
        let manifest_sha = sha256_hex(&manifest_bytes);
        if sha256_hex(&readback.body) != manifest_sha {
            return Err(SyncError::new(
                ErrorCode::Conflict,
                "manifest 写后校验不一致，可能被其他设备覆盖",
            ));
        }
        let etag = readback.etag;
        let etag_mode = client.etag_mode;

        gc_remote_blobs(client, &blob_hash);

        state::write_atomic(&self.store.pending_package_path(), &envelope)?;
        let pending = PendingSync {
            package_id: package.package_id.clone(),
            epoch: new_epoch,
            etag: etag.clone(),
            manifest_sha256: manifest_sha.clone(),
            remote_epoch: previous_epoch,
            at_ms: now,
            sections: section_states(&merged),
        };
        let mut store = self.store.clone_data();
        store.last_epoch = new_epoch;
        store.last_etag = etag.clone();
        store.last_manifest_sha256 = manifest_sha;
        store.last_sync_at_ms = now;
        store.last_result = if remote_snapshot.is_none() {
            "initialized"
        } else if mode == "push" {
            "pushed"
        } else {
            "merged"
        }
        .to_owned();
        store.etag_mode = etag_mode.as_str().to_owned();
        store.pending = Some(pending);
        self.store.replace(store)?;

        Ok(SyncOutcome {
            status: if remote_snapshot.is_none() {
                "initialized"
            } else if mode == "push" {
                "pushed"
            } else {
                "merged"
            }
            .to_owned(),
            package: Some(serde_json::to_value(&package).map_err(|_| SyncError::internal("package json"))?),
            applied,
            changed,
            conflicts,
            warnings,
            backup,
            package_id: package.package_id,
            pending: true,
            remote: RemoteState {
                epoch: new_epoch,
                etag,
                etag_mode: etag_mode.as_str().to_owned(),
            },
        })
    }

    pub fn commit(&mut self, package_id: &str) -> Result<Value> {
        if package_id.is_empty() {
            return Err(SyncError::invalid_argument("packageId 为空"));
        }
        self.store.commit_pending(package_id)?;
        Ok(json!({"ok": true}))
    }

    pub fn change_passphrase(&mut self, payload: PassphraseChangePayload) -> Result<Value> {
        crypto::normalize_passphrase(&payload.old)?;
        crypto::normalize_passphrase(&payload.new)?;
        let state = self.store.data().clone();
        let remote = resolve_remote(&state, &payload.remote)?;
        let base = WebDavClient::normalize_base(&remote.base_url, remote.allow_http)?;
        let auth = BasicAuth::new(&remote.username, &remote.password);
        let mut client = WebDavClient::new(
            base,
            auth,
            EtagMode::from_str(&state.etag_mode_or("strong")),
            remote.allow_self_signed,
            http::RequestBudget::new(MAX_SYNC_REQUESTS),
        )?;

        let manifest_file = client
            .get_optional(MANIFEST_REL, MAX_MANIFEST_BYTES)?
            .ok_or_else(|| SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"))?;
        let manifest = Manifest::from_json(&manifest_file.body)?;
        let old_keys = crypto::derive_keys(&manifest.kdf, &payload.old)?;
        if !old_keys.check_matches(&manifest.check_bytes()?) {
            return Err(SyncError::new(
                ErrorCode::WrongPassphrase,
                "旧同步口令不正确",
            ));
        }
        let mut snapshot = read_remote_snapshot(&mut client, &old_keys, &manifest_file, manifest)?;

        let new_kdf = KdfParams::new(crypto::random_salt()?);
        let new_keys = crypto::derive_keys(&new_kdf, &payload.new)?;
        let new_epoch = state.last_epoch.max(snapshot.manifest.epoch).saturating_add(1).max(1);
        snapshot.package.epoch = new_epoch;
        snapshot.package.seal()?;
        let plain = snapshot.package.to_json()?;
        let (nonce, ciphertext) = crypto::encrypt(&new_keys, &header_aad(new_epoch), &plain)?;
        let envelope = encode_envelope(new_epoch, &nonce, &ciphertext);
        let blob_hash = sha256_hex(&envelope);
        let new_manifest = Manifest::new(
            new_epoch,
            new_kdf.clone(),
            new_keys.check_bytes(),
            &blob_hash,
            envelope.len() as u64,
        );
        let manifest_bytes = new_manifest.to_json();
        let _backup = state::save_backup(
            &self.store,
            &snapshot.package.writer,
            &snapshot.manifest.kdf,
            &snapshot.manifest.check_bytes()?,
            &snapshot.envelope,
        )?;

        let blob_rel = blob_rel(&blob_hash);
        let put_blob = client.put_with_dirs(&blob_rel, &envelope, PutCondition::None, true)?;
        if !matches!(put_blob.status, 200 | 201 | 204) {
            return Err(SyncError::new(
                ErrorCode::Unreachable,
                format!("写入同步包失败（HTTP {}）", put_blob.status),
            ));
        }
        let condition = manifest_condition(&mut client, Some(snapshot.etag.as_str()));
        let mut put = client.put_with_dirs(MANIFEST_REL, &manifest_bytes, condition, false)?;
        if matches!(put.status, 400 | 405 | 428 | 501) {
            client.etag_mode = EtagMode::Verify;
            put = client.put_with_dirs(MANIFEST_REL, &manifest_bytes, PutCondition::None, false)?;
        }
        match put.status {
            200 | 201 | 204 => {}
            412 => {
                return Err(SyncError::new(
                    ErrorCode::Conflict,
                    "远端数据已被其他设备更新，请重试",
                ));
            }
            status => {
                return Err(SyncError::new(
                    ErrorCode::Unreachable,
                    format!("写入 manifest 失败（HTTP {status}）"),
                ));
            }
        }
        let readback = client.get(MANIFEST_REL, MAX_MANIFEST_BYTES)?;
        let manifest_sha = sha256_hex(&manifest_bytes);
        if sha256_hex(&readback.body) != manifest_sha {
            return Err(SyncError::new(
                ErrorCode::Conflict,
                "manifest 写后校验不一致，请重试",
            ));
        }

        // 本机缓存/待应用包同步换成新密钥，避免换口令后旧缓存打不开。
        let pending_path = self.store.pending_package_path();
        let mut pending_package_id = None;
        for path in [self.store.last_package_path(), pending_path.clone()] {
            let is_pending = path == pending_path;
            if let Ok(Some(bytes)) = state::read_optional_limited(&path, HARD_MAX_PACKAGE_BYTES + 4096)
            {
                if let Ok(envelope) = decode_envelope(&bytes) {
                    if let Ok(plain) = crypto::decrypt(
                        &old_keys,
                        &header_aad(envelope.epoch),
                        &envelope.nonce,
                        envelope.ciphertext,
                    ) {
                        if let Ok(mut package) = PlainPackage::from_json(&plain) {
                            package.epoch = new_epoch;
                            if package.seal().is_ok() {
                                if is_pending {
                                    pending_package_id = Some(package.package_id.clone());
                                }
                                if let Ok(plain) = package.to_json() {
                                    if let Ok((nonce, ciphertext)) = crypto::encrypt(
                                        &new_keys,
                                        &header_aad(new_epoch),
                                        &plain,
                                    ) {
                                        let envelope = encode_envelope(new_epoch, &nonce, &ciphertext);
                                        let _ = state::write_atomic(&path, &envelope);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        let mut store = self.store.clone_data();
        store.last_epoch = new_epoch;
        store.last_etag = readback.etag.clone();
        store.last_manifest_sha256 = manifest_sha;
        store.last_sync_at_ms = state::now_ms();
        store.last_result = "passphraseChanged".to_owned();
        store.etag_mode = client.etag_mode.as_str().to_owned();
        if let Some(pending) = store.pending.as_mut() {
            if let Some(package_id) = pending_package_id {
                pending.package_id = package_id;
            }
            pending.epoch = new_epoch;
            pending.etag = readback.etag.clone();
            pending.manifest_sha256 = sha256_hex(&manifest_bytes);
        }
        self.store.replace(store)?;
        Ok(json!({
            "ok": true,
            "remote": {"epoch": new_epoch, "etag": readback.etag},
            "warning": "旧本地备份仍需旧口令才能解密",
        }))
    }

    pub fn reset(&mut self, drop_backups: bool) -> Result<Value> {
        self.store.reset(drop_backups)?;
        Ok(json!({"ok": true}))
    }

    pub fn restore_backup(&self, id: &str, passphrase: &str) -> Result<Value> {
        restore_local(&self.store, id, passphrase)
    }

    pub fn list_backups(&self) -> Value {
        let items = state::list_backups(&self.store)
            .into_iter()
            .map(|meta| {
                json!({
                    "id": meta.id,
                    "atMs": meta.at_ms,
                    "epoch": meta.epoch,
                    "size": meta.size,
                    "writerId": meta.writer_id,
                })
            })
            .collect::<Vec<_>>();
        json!({"scope": "local", "items": items})
    }

    /// 只记录错误码，不记录口令/地址；状态页因此能显示最近一次失败类别。
    pub fn record_failure(&mut self, error: &SyncError) {
        self.store.data_mut().last_result = error.code.as_str().to_owned();
        let _ = self.store.persist();
    }

    pub fn diagnostics(&self) -> Value {
        let data = self.store.data();
        let host = http::redacted_target(&data.remote.base_url);
        let text = format!(
            "设备 {}\n远端 {}\nEpoch {}\nETag 模式 {}\n上次结果 {}\n待应用 {}\n分区 {}",
            data.device_id,
            host,
            data.last_epoch,
            if data.etag_mode.is_empty() { "unknown" } else { &data.etag_mode },
            if data.last_result.is_empty() { "never" } else { &data.last_result },
            data.pending.is_some(),
            data.sections.len()
        );
        json!({"text": text})
    }
}

// —— 远端与设备辅助 ——

struct RemoteEndpoint {
    base_url: String,
    username: String,
    /// WebDAV 密码：Zeroizing 包装，用完（Drop）即清零。
    password: Zeroizing<String>,
    allow_http: bool,
    allow_self_signed: bool,
}

fn resolve_remote(state: &SyncState, input: &RemoteInput) -> Result<RemoteEndpoint> {
    let base_url = if input.base_url.trim().is_empty() {
        state.remote.base_url.clone()
    } else {
        input.base_url.trim().to_owned()
    };
    if base_url.is_empty() {
        return Err(SyncError::not_configured("未配置 WebDAV 地址"));
    }
    let username = if input.username.is_empty() {
        state.remote.username.clone()
    } else {
        input.username.clone()
    };
    Ok(RemoteEndpoint {
        base_url,
        username,
        password: input.password.clone(),
        allow_http: input.allow_http || state.remote.allow_http,
        allow_self_signed: input.allow_self_signed || state.remote.allow_self_signed,
    })
}

fn normalize_mode(mode: &str) -> Result<&str> {
    match mode.trim() {
        "push" => Ok("push"),
        "pull" => Ok("pull"),
        "init" => Ok("init"),
        "merge" => Ok("merge"),
        "manual" => Ok("manual"),
        "auto" | "" => Ok("auto"),
        _ => Err(SyncError::invalid_argument("不支持的同步模式")),
    }
}

/// 空列表表示「不限制」；否则只允许列出的分区。
fn enabled_set(names: &[String]) -> Option<std::collections::BTreeSet<String>> {
    if names.is_empty() {
        return None;
    }
    Some(
        names
            .iter()
            .map(|name| name.trim().to_owned())
            .filter(|name| !name.is_empty())
            .collect(),
    )
}

fn filter_sections(
    sections: &BTreeMap<String, Value>,
    enabled: &Option<std::collections::BTreeSet<String>>,
) -> BTreeMap<String, Value> {
    match enabled {
        None => sections.clone(),
        Some(enabled) => sections
            .iter()
            .filter(|(name, _)| enabled.contains(*name))
            .map(|(name, value)| (name.clone(), value.clone()))
            .collect(),
    }
}

fn section_enabled(
    enabled: &Option<std::collections::BTreeSet<String>>,
    name: &str,
) -> bool {
    enabled.as_ref().is_none_or(|enabled| enabled.contains(name))
}

fn sanitize_token(value: &str, limit: usize) -> String {
    value
        .trim()
        .chars()
        .filter(|ch| !ch.is_control())
        .take(limit)
        .collect()
}

fn sanitize_text(value: &str, limit: usize) -> String {
    sanitize_token(value, limit)
}

fn sections_from_package(package: &PlainPackage) -> BTreeMap<String, Section> {
    package
        .sections
        .iter()
        .map(|(name, value)| (name.clone(), Section::from_json(value)))
        .collect()
}

fn sections_to_payload(sections: &BTreeMap<String, Section>) -> BTreeMap<String, Value> {
    sections
        .iter()
        .map(|(name, section)| (name.clone(), section.to_json()))
        .collect()
}

fn sections_payload(sections: &BTreeMap<String, Section>) -> BTreeMap<String, Value> {
    sections
        .iter()
        .map(|(name, section)| (name.clone(), section.payload_view()))
        .collect()
}

/// 本机快照 → 带 rev 的规范分区。
fn prepare_local(
    raw: &BTreeMap<String, Value>,
    clocks: &BTreeMap<String, Rev>,
    state: &SyncState,
    device_id: &str,
    now: i64,
) -> (BTreeMap<String, Section>, Vec<String>) {
    let mut out = BTreeMap::new();
    let mut changed = Vec::new();
    for (name, value) in raw {
        let mut section = Section::from_json(value);
        let previous = state.sections.get(name);
        let content_hash = section.content_hash();
        let clock = clocks.get(name).cloned().unwrap_or_default();
        let content_changed = previous.is_none_or(|previous| previous.hash != content_hash);
        let clock_changed = previous.is_none_or(|previous| clock > previous.rev);
        if content_changed || clock_changed {
            let base = match previous {
                Some(previous) => previous.rev.clone().max(clock),
                None => clock,
            };
            let rev = merge::next_rev(&base, now, device_id);
            section.rev = rev.clone();
            let tombstones = previous
                .map(|previous| previous.tombstones.as_slice())
                .unwrap_or(&[]);
            for item in section.items.values_mut() {
                let unchanged = previous
                    .and_then(|previous| previous.items.get(&item.id))
                    .is_some_and(|known| known.hash == item.payload_hash())
                    && !tombstones.contains(&item.id);
                if unchanged {
                    if let Some(known) = previous.and_then(|previous| previous.items.get(&item.id)) {
                        item.rev = known.rev.clone();
                    }
                } else {
                    item.rev = rev.clone();
                }
            }
            if let Some(previous) = previous {
                for (id, known) in &previous.items {
                    if section.items.contains_key(id) {
                        continue;
                    }
                    // 已经存在的墓碑沿用原 rev，才能按 90 天保留期自然过期；
                    // 只有本次新删除的条目才用新 rev。
                    let tombstone_rev = if previous.tombstones.contains(id) {
                        known.rev.clone()
                    } else {
                        rev.clone()
                    };
                    section.items.insert(
                        id.clone(),
                        merge::Item {
                            id: id.clone(),
                            rev: tombstone_rev,
                            deleted: true,
                            data: None,
                            extra: Map::new(),
                        },
                    );
                }
            }
            changed.push(name.clone());
        } else if let Some(previous) = previous {
            section.rev = previous.rev.clone();
            for item in section.items.values_mut() {
                if let Some(known) = previous.items.get(&item.id) {
                    item.rev = known.rev.clone();
                }
            }
            for id in &previous.tombstones {
                if section.items.contains_key(id) {
                    continue;
                }
                let rev = previous
                    .items
                    .get(id)
                    .map(|known| known.rev.clone())
                    .unwrap_or_else(|| previous.rev.clone());
                section.items.insert(
                    id.clone(),
                    merge::Item {
                        id: id.clone(),
                        rev,
                        deleted: true,
                        data: None,
                        extra: Map::new(),
                    },
                );
            }
        }
        out.insert(name.clone(), section);
    }
    (out, changed)
}

/// `push` / 首次初始化：本机数据覆盖远端，但保留远端的未知键/未知分区。
fn push_merge(
    local: &BTreeMap<String, Section>,
    remote: &BTreeMap<String, Section>,
    last: Option<&BTreeMap<String, Section>>,
    supported_keys: &BTreeMap<String, Vec<String>>,
    device_id: &str,
    now_ms: i64,
) -> BTreeMap<String, Section> {
    let mut merged = local.clone();
    for (name, local_section) in merged.iter_mut() {
        let supported = supported_keys.get(name).map(Vec::as_slice);
        if let Some(remote_section) = remote.get(name) {
            merge::merge_extra(&mut local_section.extra, &remote_section.extra);
            if local_section.kind == "value" {
                local_section.data = Some(merge::merge_unknown(
                    local_section.data.as_ref(),
                    remote_section.data.as_ref(),
                    supported,
                ));
            } else {
                for (id, item) in local_section.items.iter_mut() {
                    if let Some(remote_item) = remote_section.items.get(id) {
                        item.data = Some(merge::merge_unknown(
                            item.data.as_ref(),
                            remote_item.data.as_ref(),
                            supported,
                        ));
                    }
                }
            }
        }
        if let Some(last_section) = last.and_then(|last| last.get(name)) {
            merge::merge_extra(&mut local_section.extra, &last_section.extra);
        }
        // 显式覆盖：本机版本必须排在旧远端版本之后，否则另一台还持有旧包的
        // 设备下次合并会把「刚覆盖上去的内容」判成旧值。
        let remote_rev = remote
            .get(name)
            .map(|section| section.rev.clone())
            .unwrap_or_default();
        let rev = merge::next_rev(&local_section.rev.clone().max(remote_rev), now_ms, device_id);
        local_section.rev = rev.clone();
        for item in local_section.items.values_mut() {
            if item.rev < rev {
                item.rev = rev.clone();
            }
        }
        // 显式覆盖必须为「远端独有、本机没有」的条目生成墓碑：否则仍持有旧数据的
        // 设备下次合并会保留这些条目并推回远端，把覆盖静默撤销（远端独有的分区
        // 下面整体保留，条目策略必须与分区策略对齐，否则删除无法传播）。
        // 放在 rev 提升之后：远端已有墓碑沿用原 rev，90 天保留期才能自然过期；
        // 活条目用新 rev 覆盖成墓碑，才能压过其它设备手里的旧副本。
        if let Some(remote_section) = remote.get(name) {
            if local_section.is_list() {
                for (id, remote_item) in &remote_section.items {
                    if local_section.items.contains_key(id) {
                        continue;
                    }
                    let item = if remote_item.deleted {
                        remote_item.clone()
                    } else {
                        merge::Item {
                            id: id.clone(),
                            rev: rev.clone(),
                            deleted: true,
                            data: None,
                            extra: Map::new(),
                        }
                    };
                    local_section.items.insert(id.clone(), item);
                }
            }
        }
    }
    for (name, remote_section) in remote {
        merged.entry(name.clone()).or_insert_with(|| remote_section.clone());
    }
    if let Some(last) = last {
        for (name, last_section) in last {
            if !merged.contains_key(name) && !remote.contains_key(name) {
                merged.insert(name.clone(), last_section.clone());
            }
        }
    }
    merged
}

fn section_states(sections: &BTreeMap<String, Section>) -> BTreeMap<String, SectionState> {
    let mut out = BTreeMap::new();
    for (name, section) in sections {
        let mut items = BTreeMap::new();
        let mut tombstones = Vec::new();
        for item in section.items.values() {
            items.insert(
                item.id.clone(),
                ItemState { hash: item.payload_hash(), rev: item.rev.clone() },
            );
            if item.deleted {
                tombstones.push(item.id.clone());
            }
        }
        out.insert(
            name.clone(),
            SectionState {
                hash: section.content_hash(),
                rev: section.rev.clone(),
                items,
                tombstones,
            },
        );
    }
    out
}

struct RemoteSnapshot {
    manifest: Manifest,
    manifest_sha: String,
    etag: String,
    envelope: Vec<u8>,
    package: PlainPackage,
}

fn read_remote_snapshot(
    client: &mut WebDavClient,
    keys: &Keys,
    manifest_file: &webdav::GetFile,
    manifest: Manifest,
) -> Result<RemoteSnapshot> {
    let file = client
        .get(&blob_rel(&manifest.blob_sha256), HARD_MAX_PACKAGE_BYTES + 4096)
        .map_err(|error| {
            if error.code == ErrorCode::RemoteMissing {
                SyncError::remote_corrupt("远端同步包缺失")
            } else {
                error
            }
        })?;
    if file.body.len() as u64 != manifest.blob_size {
        return Err(SyncError::remote_corrupt("blob size mismatch"));
    }
    if sha256_hex(&file.body) != manifest.blob_sha256 {
        return Err(SyncError::remote_corrupt("blob hash mismatch"));
    }
    let envelope = decode_envelope(&file.body)?;
    if envelope.epoch != manifest.epoch {
        return Err(SyncError::remote_corrupt("epoch mismatch"));
    }
    let plain = crypto::decrypt(keys, &header_aad(manifest.epoch), &envelope.nonce, envelope.ciphertext)?;
    let package = PlainPackage::from_json(&plain)?;
    if package.epoch != manifest.epoch {
        return Err(SyncError::remote_corrupt("package epoch mismatch"));
    }
    package.verify_id()?;
    Ok(RemoteSnapshot {
        manifest_sha: sha256_hex(&manifest_file.body),
        etag: manifest_file.etag.clone(),
        manifest,
        envelope: file.body,
        package,
    })
}

fn load_last_sections(
    store: &StateStore,
    keys: &Keys,
) -> Result<Option<BTreeMap<String, Section>>> {
    let Some(bytes) =
        state::read_optional_limited(&store.last_package_path(), HARD_MAX_PACKAGE_BYTES + 4096)?
    else {
        return Ok(None);
    };
    let envelope = decode_envelope(&bytes)?;
    let plain = crypto::decrypt(keys, &header_aad(envelope.epoch), &envelope.nonce, envelope.ciphertext)?;
    let package = PlainPackage::from_json(&plain)?;
    Ok(Some(sections_from_package(&package)))
}

fn blob_rel(hash: &str) -> String {
    format!("{BLOBS_DIR}/{hash}.dvpkg")
}

fn manifest_condition(client: &WebDavClient, etag: Option<&str>) -> PutCondition {
    if !client.etag_mode.conditional() {
        return PutCondition::None;
    }
    match etag {
        Some(etag) if !etag.is_empty() => PutCondition::IfMatch(etag.to_owned()),
        _ => PutCondition::IfNoneMatchStar,
    }
}

fn gc_remote_blobs(client: &mut WebDavClient, current: &str) {
    if client.budget.remaining() < 2 {
        return;
    }
    let Ok(propfind) = client.propfind(BLOBS_DIR, 1) else {
        return;
    };
    let entries = webdav::blob_entries(&propfind);
    if entries.values().any(|modified| modified.is_none()) {
        // 服务器不给修改时间就全部保留（包很小，宁可多留）。
        return;
    }
    let Some(deletions) = blob_gc_plan(&entries, current, state::REMOTE_BLOB_KEEP) else {
        // 任何一条 HTTP-date 解析失败就没法判新旧：全部保留（与服务器不给时间同策）。
        return;
    };
    for hash in deletions {
        if client.budget.remaining() <= 1 {
            break;
        }
        let _ = client.delete(&format!("{BLOBS_DIR}/{hash}.dvpkg"));
    }
}

/// 规划要删除的 blob：把每条 HTTP-date 解析成时间戳后倒序，保留最新的
/// `keep` 个（含 `current`），其余删除。
///
/// 必须先解析再排序：HTTP-date 是文本格式，字符串序≠时间序——月份名、星期名
/// 与年份边界都会排错（如 "Wed, 31 Dec 2025 …" 字符串序反而排在
/// "Thu, 01 Jan 2026 …" 之后，'W' > 'T'），按字符串排序会误删真正最新的包。
/// 任一条日期解析失败返回 None，由调用方全部保留，避免误判新旧删错包。
fn blob_gc_plan(
    entries: &BTreeMap<String, Option<String>>,
    current: &str,
    keep: usize,
) -> Option<Vec<String>> {
    let mut dated: Vec<(&str, time::OffsetDateTime)> = Vec::with_capacity(entries.len());
    for (hash, modified) in entries {
        if hash == current {
            continue;
        }
        let raw = modified.as_deref().unwrap_or_default();
        let when =
            time::OffsetDateTime::parse(raw, &time::format_description::well_known::Rfc2822)
                .ok()?;
        dated.push((hash.as_str(), when));
    }
    dated.sort_by(|left, right| right.1.cmp(&left.1));
    Some(
        dated
            .into_iter()
            .skip(keep.saturating_sub(1))
            .map(|(hash, _)| hash.to_owned())
            .collect(),
    )
}

// —— 测试连接 / 备份 ——

fn test_connection(state: &SyncState, input: &RemoteInput) -> Result<Value> {
    let remote = resolve_remote(state, input)?;
    let base = WebDavClient::normalize_base(&remote.base_url, remote.allow_http)?;
    let auth = BasicAuth::new(&remote.username, &remote.password);
    let mut client = WebDavClient::new(
        base,
        auth,
        EtagMode::from_str(&state.etag_mode_or("strong")),
        remote.allow_self_signed,
        http::RequestBudget::new(8),
    )?;

    let mut warnings = Vec::new();
    if remote.allow_http || client.base().scheme() == "http" {
        warnings.push("insecureHttp".to_owned());
    }
    let mut base_ok = true;
    match client.propfind("", 0) {
        Ok(_) => {}
        Err(error) if error.code == ErrorCode::RemoteMissing => base_ok = false,
        Err(error) => return Err(error),
    }
    let remote_exists = match client.propfind(MANIFEST_REL, 0) {
        Ok(_) => true,
        Err(error) if error.code == ErrorCode::RemoteMissing => false,
        Err(error) => return Err(error),
    };
    let writable = match client.options("") {
        Ok(options) => {
            let allow = options.allow.to_ascii_uppercase();
            if allow.is_empty() {
                None
            } else {
                Some(allow.contains("PUT") || allow.contains("MKCOL"))
            }
        }
        Err(_) => None,
    };
    match client.etag_mode {
        EtagMode::Weak => warnings.push("weakEtag".to_owned()),
        EtagMode::None => warnings.push("noEtag".to_owned()),
        EtagMode::Verify => warnings.push("verifyMode".to_owned()),
        EtagMode::Strong => {}
    }
    Ok(json!({
        "status": if base_ok { "ok" } else { "notFound" },
        "authScheme": if remote.username.is_empty() { "none" } else { "basic" },
        "etagMode": client.etag_mode.as_str(),
        "writable": writable,
        "remoteExists": remote_exists,
        "warnings": warnings,
    }))
}

fn remote_backups(state: &SyncState, input: &RemoteInput, passphrase: &str) -> Result<Value> {
    let remote = resolve_remote(state, input)?;
    let base = WebDavClient::normalize_base(&remote.base_url, remote.allow_http)?;
    let auth = BasicAuth::new(&remote.username, &remote.password);
    let mut client = WebDavClient::new(
        base,
        auth,
        EtagMode::from_str(&state.etag_mode_or("strong")),
        remote.allow_self_signed,
        http::RequestBudget::new(6),
    )?;
    let manifest_file = client
        .get_optional(MANIFEST_REL, MAX_MANIFEST_BYTES)?
        .ok_or_else(|| SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"))?;
    let manifest = Manifest::from_json(&manifest_file.body)?;
    let keys = crypto::derive_keys(&manifest.kdf, passphrase)?;
    if !keys.check_matches(&manifest.check_bytes()?) {
        return Err(SyncError::new(
            ErrorCode::WrongPassphrase,
            "同步口令不正确",
        ));
    }
    let propfind = client.propfind(BLOBS_DIR, 1)?;
    let entries = webdav::blob_entries(&propfind);
    let items = entries
        .into_iter()
        .map(|(hash, modified)| {
            json!({
                "id": hash,
                "modified": modified,
                "current": hash == manifest.blob_sha256,
            })
        })
        .collect::<Vec<_>>();
    Ok(json!({"scope": "remote", "items": items}))
}

fn restore_remote(
    state: &SyncState,
    input: &RemoteInput,
    passphrase: &str,
    id: &str,
) -> Result<Value> {
    if !package::is_sha256_hex(id) {
        return Err(SyncError::invalid_argument("远端备份 id 无效"));
    }
    let remote = resolve_remote(state, input)?;
    let base = WebDavClient::normalize_base(&remote.base_url, remote.allow_http)?;
    let auth = BasicAuth::new(&remote.username, &remote.password);
    let mut client = WebDavClient::new(
        base,
        auth,
        EtagMode::from_str(&state.etag_mode_or("strong")),
        remote.allow_self_signed,
        http::RequestBudget::new(6),
    )?;
    let manifest_file = client
        .get_optional(MANIFEST_REL, MAX_MANIFEST_BYTES)?
        .ok_or_else(|| SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"))?;
    let manifest = Manifest::from_json(&manifest_file.body)?;
    let keys = crypto::derive_keys(&manifest.kdf, passphrase)?;
    if !keys.check_matches(&manifest.check_bytes()?) {
        return Err(SyncError::new(
            ErrorCode::WrongPassphrase,
            "同步口令不正确",
        ));
    }
    let file = client.get(&format!("{BLOBS_DIR}/{id}.dvpkg"), HARD_MAX_PACKAGE_BYTES + 4096)?;
    if sha256_hex(&file.body) != id {
        return Err(SyncError::remote_corrupt("备份哈希不一致"));
    }
    let envelope = decode_envelope(&file.body)?;
    let plain = crypto::decrypt(
        &keys,
        &header_aad(envelope.epoch),
        &envelope.nonce,
        envelope.ciphertext,
    )?;
    let package = PlainPackage::from_json(&plain)?;
    package.verify_id()?;
    let package = serde_json::to_value(&package)
        .map_err(|_| SyncError::internal("package json"))?;
    Ok(json!({"scope": "remote", "package": package}))
}

fn restore_local(store: &StateStore, id: &str, passphrase: &str) -> Result<Value> {
    let (meta, bytes) = state::read_backup(store, id)?;
    let keys = crypto::derive_keys(&meta.kdf, passphrase)?;
    let check = base64_check(&meta.check)?;
    if !keys.check_matches(&check) {
        return Err(SyncError::new(
            ErrorCode::WrongPassphrase,
            "同步口令不正确",
        ));
    }
    let envelope = decode_envelope(&bytes)?;
    let plain = crypto::decrypt(
        &keys,
        &header_aad(envelope.epoch),
        &envelope.nonce,
        envelope.ciphertext,
    )?;
    let package = PlainPackage::from_json(&plain)?;
    package.verify_id()?;
    let package = serde_json::to_value(&package)
        .map_err(|_| SyncError::internal("package json"))?;
    Ok(json!({"scope": "local", "package": package}))
}

fn base64_check(value: &str) -> Result<[u8; crypto::CHECK_LEN]> {
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine as _;
    let bytes = B64
        .decode(value.as_bytes())
        .map_err(|_| SyncError::remote_corrupt("备份 check 无效"))?;
    if bytes.len() != crypto::CHECK_LEN {
        return Err(SyncError::remote_corrupt("备份 check 长度"));
    }
    let mut out = [0u8; crypto::CHECK_LEN];
    out.copy_from_slice(&bytes);
    Ok(out)
}

// —— call 分发 ——

/// JSON 进、JSON 出。`op` 语义见设计文档 §7.2。
///
/// 成功：`{"ok":true,"data":...}`；
/// 失败：`{"ok":false,"code":"WRONG_PASSPHRASE","error":"…","retryable":false}`。
/// `retryable` 告诉调用方该错误原样重试是否可能成功：网络抖动/限流类为 true；
/// 鉴权失败、重定向拒绝、格式错误为 false（重试不会变好，需人工介入）。
/// 错误文案不含口令、密码、Authorization 或带 query 的完整 URL。
pub fn call(op: &str, payload: &str) -> String {
    let payload_value = if payload.trim().is_empty() {
        json!({})
    } else {
        match serde_json::from_str::<Value>(payload) {
            Ok(value) => value,
            Err(_) => {
                return error_json(SyncError::invalid_argument("参数不是合法 JSON"));
            }
        }
    };
    match dispatch(op, &payload_value) {
        Ok(data) => json!({"ok": true, "data": data}).to_string(),
        Err(error) => error_json(error),
    }
}

fn error_json(error: SyncError) -> String {
    let mut value = json!({
        "ok": false,
        "code": error.code.as_str(),
        "error": error.message,
        "retryable": error.retryable,
    });
    if let Some(retry_after) = error.retry_after_ms {
        value["retryAfterMs"] = json!(retry_after);
    }
    value.to_string()
}

fn dispatch(op: &str, payload: &Value) -> Result<Value> {
    match op {
        "configure" => {
            let input: ConfigurePayload = from_value(payload)?;
            let dir = resolve_data_dir(payload)?;
            let mut engine = Engine::open(&dir)?;
            engine.configure(input)
        }
        "status" => {
            let engine = open_engine(payload)?;
            Ok(engine.status())
        }
        "test" => {
            let _gate = SyncGate::acquire()?;
            let engine = open_engine(payload)?;
            let input: TestPayload = from_value(payload)?;
            test_connection(engine.state(), &input.remote)
        }
        "sync" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = open_engine(payload)?;
            let input: SyncRequest = from_value(payload)?;
            match engine.sync(input) {
                Ok(outcome) => {
                    serde_json::to_value(outcome).map_err(|_| SyncError::internal("结果序列化失败"))
                }
                Err(error) => {
                    engine.record_failure(&error);
                    Err(error)
                }
            }
        }
        "commit" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = open_engine(payload)?;
            let input: CommitPayload = from_value(payload)?;
            engine.commit(&input.package_id)
        }
        "backup.list" => {
            let engine = open_engine(payload)?;
            let input: BackupListPayload = from_value(payload)?;
            if input.scope == "remote" {
                let _gate = SyncGate::acquire()?;
                remote_backups(engine.state(), &input.remote, &input.passphrase)
            } else {
                Ok(engine.list_backups())
            }
        }
        "backup.restore" => {
            let engine = open_engine(payload)?;
            let input: BackupRestorePayload = from_value(payload)?;
            if input.scope == "remote" {
                let _gate = SyncGate::acquire()?;
                restore_remote(engine.state(), &input.remote, &input.passphrase, &input.id)
            } else {
                engine.restore_backup(&input.id, &input.passphrase)
            }
        }
        "passphrase.change" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = open_engine(payload)?;
            let input: PassphraseChangePayload = from_value(payload)?;
            engine.change_passphrase(input)
        }
        "reset" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = open_engine(payload)?;
            let input: ResetPayload = from_value(payload)?;
            engine.reset(input.drop_backups)
        }
        "diagnostics" => {
            let engine = open_engine(payload)?;
            Ok(engine.diagnostics())
        }
        _ => Err(SyncError::invalid_argument("不支持的同步操作")),
    }
}

fn open_engine(payload: &Value) -> Result<Engine> {
    Engine::open(&resolve_data_dir(payload)?)
}

fn from_value<T: DeserializeOwned>(value: &Value) -> Result<T> {
    serde_json::from_value(value.clone()).map_err(|_| SyncError::invalid_argument("参数格式不正确"))
}

#[cfg(test)]
mod tests;
