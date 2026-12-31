//! C ABI：各端（C# / Swift / Kotlin）通过它调用共享核心。
//!
//! 约定：
//! - 所有返回 `*mut c_char` 的函数返回 UTF-8 JSON，调用方负责 `dv_string_free`；
//! - 所有指针参数可以为空（返回 ok=false 的 JSON，而不是崩溃）；
//! - 统一响应 `{"ok":true,"data":...}` / `{"ok":false,"error":"..."}`。

use std::ffi::{c_void, CStr, CString};
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;

use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};

use crate::error::{sanitize_error_text, MediaError};
use crate::hub::MediaHub;
use crate::lines::{self, ProbeReport};
use crate::models::{
    Person,
    MediaInfo,
    Envelope, Genre, ImageSource, ItemSource, ListQuery, MediaBundle, MediaDetail, MediaItem,
    MediaLibrary, Paged, PlayRecord, PlaySource, SourceFailure,
};
use crate::sources::{self, MediaSource, SourceConfig};
use crate::stats;

/// 句柄持有一个多态媒体源。具体是飞牛还是 Emby 由 `kind` 决定，
/// 上层（C# / Swift / Kotlin）看到的接口完全一样。
pub struct SourceHandle {
    inner: Box<dyn MediaSource>,
}

fn read_cstr(ptr: *const c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .ok()
        .map(|s| s.to_string())
}

fn write_json<T: Serialize>(value: &Envelope<T>) -> *mut c_char {
    let text = serde_json::to_string(value).unwrap_or_else(|_| {
        r#"{"ok":false,"error":"serialize failed"}"#.to_string()
    });
    CString::new(text)
        .map(|c| c.into_raw())
        .unwrap_or(ptr::null_mut())
}

fn reply<T: Serialize>(result: Result<T, MediaError>) -> *mut c_char {
    let envelope = match result {
        Ok(data) => Envelope::ok(data),
        // 服务器文本（响应外壳 msg、解析失败的原文摘录等）与网络错误链都不受信，
        // 在边界统一清洗（口径同三端外壳 sanitizeErrorDetail），三端一次覆盖
        // （Android JNI 只转发）。code 原样保留：外壳的重试 / 登录失效判断靠它，
        // 不靠文本；核心内部匹配也只看 code，清洗不影响。
        Err(MediaError::Api { code, msg }) => Envelope::err(sanitize_error_text(&msg), Some(code)),
        Err(MediaError::Custom { code, message, retryable }) => {
            Envelope::err_with_retryable(sanitize_error_text(&message), None, Some(code), retryable)
        }
        Err(MediaError::Provider { code, message, retryable }) => {
            Envelope::err_with_retryable(sanitize_error_text(message), None, Some(code.to_string()), retryable)
        }
        Err(err) => Envelope::err(sanitize_error_text(&err.to_string()), None),
    };
    write_json(&envelope)
}

/// `DVPLAYER_TIMING=1` 时打印每次核心调用的耗时，排查「哪一步慢」用。
fn timing_enabled() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| {
        std::env::var("DVPLAYER_TIMING")
            .map(|v| v != "0" && !v.is_empty())
            .unwrap_or(false)
    })
}

fn guard<F>(name: &'static str, f: F) -> *mut c_char
where
    F: FnOnce() -> *mut c_char,
{
    let started = std::time::Instant::now();
    let out = catch_unwind(AssertUnwindSafe(f)).unwrap_or_else(|_| {
        let envelope: Envelope<()> = Envelope::err_with_code("rust panic", None, Some("PANIC".into()));
        write_json(&envelope)
    });
    if timing_enabled() {
        let ms = started.elapsed().as_millis();
        if ms >= 3 {
            eprintln!("[core] {name} {ms}ms");
        }
    }
    out
}

/// 自建库与文件夹操作。用与其它媒体调用相同的响应和字符串释放约定。
#[no_mangle]
pub extern "C" fn dv_catalog_call(payload: *const c_char) -> *mut c_char {
    guard("dv_catalog_call", || {
        let result = read_cstr(payload)
            .ok_or_else(invalid_config)
            .and_then(|text| {
                let text = zeroize::Zeroizing::new(text);
                let request = serde_json::from_str(&text).map_err(|_| invalid_config())?;
                crate::catalog::call(request).map_err(MediaError::Other)
            });
        reply(result)
    })
}

fn invalid_config() -> MediaError {
    MediaError::Provider {
        code: "INVALID_CONFIG",
        message: "invalid source config",
        retryable: false,
    }
}

/// 一个源的全部线路：类型（本地 / 远程 / 中继）、协议、主机、端口、
/// 哪条是当前线路。`config` 是 SourceConfig 的 JSON。
///
/// 返回 `{"lines":[{url,kind,kindLabel,scheme,host,port,address,current}]}`。
/// 不联网，界面点开线路选择器时先调它，再调 [`dv_lines_probe`] 测速。
#[no_mangle]
pub extern "C" fn dv_lines_inspect(config: *const c_char) -> *mut c_char {
    guard("dv_lines_inspect", || {
        let parsed = read_cstr(config)
            .ok_or_else(invalid_config)
            .and_then(|json| serde_json::from_str::<SourceConfig>(&json).map_err(|_| invalid_config()));
        match parsed {
            Ok(source) => {
                let lines = lines::inspect(&source);
                reply(Ok(serde_json::json!({ "lines": lines })))
            }
            Err(error) => reply::<serde_json::Value>(Err(error)),
        }
    })
}

/// 逐条测速（TCP 建连耗时），返回同样的线路信息加上
/// `reachable` / `latencyMs`，以及延迟最低且可达的 `best`。
/// `timeout_ms` <= 0 时用默认 4000ms。阻塞调用，界面放后台线程。
#[no_mangle]
pub extern "C" fn dv_lines_probe(config: *const c_char, timeout_ms: i32) -> *mut c_char {
    guard("dv_lines_probe", || {
        let parsed = read_cstr(config)
            .ok_or_else(invalid_config)
            .and_then(|json| serde_json::from_str::<SourceConfig>(&json).map_err(|_| invalid_config()));
        match parsed {
            Ok(source) => {
                let timeout = if timeout_ms <= 0 {
                    lines::DEFAULT_PROBE_TIMEOUT_MS
                } else {
                    u32::try_from(timeout_ms).unwrap_or(lines::DEFAULT_PROBE_TIMEOUT_MS)
                }
                .clamp(300, 15_000);
                let report: ProbeReport =
                    lines::probe(&source, std::time::Duration::from_millis(timeout.into()));
                reply(Ok(report))
            }
            Err(error) => reply::<serde_json::Value>(Err(error)),
        }
    })
}

/// 读上次缓存的库统计（电影 / 剧集数量）。纯本地，不联网。
///
/// `config` 是 SourceConfig 的 JSON，`cache_dir` 是应用缓存目录；没有缓存 /
/// 文件损坏 / 源类型改过时返回 ok=false，界面按「还没有统计」处理。
#[no_mangle]
pub extern "C" fn dv_source_counts_cached(
    config: *const c_char,
    cache_dir: *const c_char,
) -> *mut c_char {
    guard("dv_source_counts_cached", || {
        let parsed = read_cstr(config)
            .ok_or_else(invalid_config)
            .and_then(|json| serde_json::from_str::<SourceConfig>(&json).map_err(|_| invalid_config()));
        match parsed {
            Ok(source) => {
                let dir = read_cstr(cache_dir).unwrap_or_default();
                match stats::cached(&source, &dir) {
                    Some(counts) => reply(Ok(counts)),
                    None => reply::<stats::SourceCounts>(Err(MediaError::Provider {
                        code: "NO_STATS_CACHE",
                        message: "还没有缓存过这个源的统计",
                        retryable: false,
                    })),
                }
            }
            Err(error) => reply::<stats::SourceCounts>(Err(error)),
        }
    })
}

/// 拉取库统计（电影 / 剧集数量），成功时写回缓存。阻塞调用，界面放后台线程。
///
/// `max_age_ms > 0` 且缓存还新鲜时直接返回缓存、不联网；`<= 0` 强制刷新。
/// 拿不到统计（源不支持 / 请求失败）返回 ok=false，界面整行不显示。
#[no_mangle]
pub extern "C" fn dv_source_counts(
    config: *const c_char,
    cache_dir: *const c_char,
    max_age_ms: i64,
) -> *mut c_char {
    guard("dv_source_counts", || {
        let parsed = read_cstr(config)
            .ok_or_else(invalid_config)
            .and_then(|json| serde_json::from_str::<SourceConfig>(&json).map_err(|_| invalid_config()));
        match parsed {
            Ok(source) => {
                let dir = read_cstr(cache_dir).unwrap_or_default();
                reply(stats::refresh(&source, &dir, max_age_ms))
            }
            Err(error) => reply::<stats::SourceCounts>(Err(error)),
        }
    })
}

/// 拉取库统计，但优先复用 hub 里该源已登录的实例（见
/// [`stats::refresh_with`]）。
///
/// 为什么需要这个变体：部分服务端对「同 DeviceId 重新登录」会轮换 token 并
/// 立即作废旧 token。统计若另起实例重新登录，会把正在浏览的实例的 token
/// 顶掉，之后浏览全部 401。有已连接实例时直接用实例调 `counts`，不再登录；
/// hub 里没有这个源时才退回 [`dv_source_counts`] 的新建登录路径。
///
/// `max_age_ms > 0` 且缓存还新鲜时直接返回缓存、不联网；`<= 0` 强制刷新。
/// 阻塞调用，界面放后台线程。
#[no_mangle]
pub extern "C" fn dv_hub_source_counts(
    handle: *const HubHandle,
    config: *const c_char,
    cache_dir: *const c_char,
    max_age_ms: i64,
) -> *mut c_char {
    guard("dv_hub_source_counts", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<stats::SourceCounts>(Err(MediaError::Other("null handle".into())));
        };
        let parsed = read_cstr(config)
            .ok_or_else(invalid_config)
            .and_then(|json| serde_json::from_str::<SourceConfig>(&json).map_err(|_| invalid_config()));
        match parsed {
            Ok(source) => {
                let dir = read_cstr(cache_dir).unwrap_or_default();
                // 读锁只用来查实例、查到就放：refresh_with 要联网（counts 请求），
                // 旧口径读锁覆盖整个网络——后台一轮慢统计会把建连挂适配器要的
                // 写锁 convoy 卡住，顶栏刷新后整页状态点全灰、成功的不点亮。
                // 实例用 Arc 带出读锁，生命周期不受放锁影响。
                let instance = h.read().source_instance_owned(&source.id);
                let _gate = h.queries.enter();
                reply(stats::refresh_with(&source, &dir, max_age_ms, instance.as_deref()))
            }
            Err(error) => reply::<stats::SourceCounts>(Err(error)),
        }
    })
}

/// 自定义源入口（导入预览、确认、探测、解锁、更新、刷新、删除、设置等）。
///
/// `op` 是操作名，`payload` 是 JSON；`key` 是导入密钥（可为空），单独传参，
/// 不进入普通 JSON、日志或响应。返回统一 `{ok,data|error}`。
#[no_mangle]
pub extern "C" fn dv_custom_call(
    op: *const c_char,
    payload: *const c_char,
    key: *const c_char,
) -> *mut c_char {
    guard("dv_custom_call", || {
        let Some(op) = read_cstr(op) else {
            return reply::<serde_json::Value>(Err(MediaError::Custom {
                code: "INVALID_ARGUMENT".into(),
                message: "缺少操作名".into(),
                retryable: false,
            }));
        };
        let payload = read_cstr(payload).unwrap_or_default();
        let key = read_cstr(key).map(zeroize::Zeroizing::new);
        reply(crate::custom::api::call(&op, &payload, key.as_deref().map(|s| s.as_str())))
    })
}

/// 支持的适配器类型，返回 `["fnos"]`。界面用它填「添加源」的下拉框。
#[no_mangle]
pub extern "C" fn dv_source_kinds() -> *mut c_char {
    guard("dv_source_kinds", || reply(Ok(sources::SUPPORTED_KINDS)))
}

/// 注入客户端标识（设备名 / 应用版本），供 Emby / Jellyfin 的认证头用。
///
/// 各端启动时调一次（建媒体源之前）；空串表示该项用编译期兜底。详见
/// [crate::sources::set_client_info]。
#[no_mangle]
pub extern "C" fn dv_set_client_info(device: *const c_char, version: *const c_char) {
    let device = read_cstr(device).unwrap_or_default();
    let version = read_cstr(version).unwrap_or_default();
    sources::set_client_info(&device, &version);
}

/// 创建源。config 是 JSON：
/// {"id":"fnos-1","name":"飞牛影视","kind":"fnos","base":"http://host:8005","username":"","password":""}
///
/// `kind` 不认识时返回空指针（调用方按「不支持的类型」提示）。
#[no_mangle]
pub extern "C" fn dv_source_create(config: *const c_char) -> *mut SourceHandle {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(json) = read_cstr(config) else {
            return ptr::null_mut();
        };

        let Ok(parsed) = serde_json::from_str::<SourceConfig>(&json) else {
            return ptr::null_mut();
        };

        let Some(source) = sources::create(&parsed) else {
            return ptr::null_mut();
        };

        Box::into_raw(Box::new(SourceHandle { inner: source }))
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn dv_source_free(handle: *mut SourceHandle) {
    if !handle.is_null() {
        unsafe {
            drop(Box::from_raw(handle));
        }
    }
}

#[no_mangle]
pub extern "C" fn dv_string_free(text: *mut c_char) {
    if !text.is_null() {
        unsafe {
            drop(CString::from_raw(text));
        }
    }
}

/// 登录。成功返回 {"ok":true,"data":{"name":"..."}}。
#[no_mangle]
pub extern "C" fn dv_connect(handle: *mut SourceHandle) -> *mut c_char {
    guard("dv_connect", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };

        match h.inner.login() {
            Ok(()) => reply(Ok(serde_json::json!({
                "name": h.inner.name(),
                "kind": h.inner.kind(),
            }))),
            Err(e) => reply::<()>(Err(e)),
        }
    })
}

#[no_mangle]
pub extern "C" fn dv_libraries(handle: *mut SourceHandle) -> *mut c_char {
    guard("dv_libraries", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<Vec<MediaLibrary>>(Err(MediaError::Other("null handle".into())));
        };
        reply(h.inner.libraries())
    })
}

#[no_mangle]
pub extern "C" fn dv_items(
    handle: *mut SourceHandle,
    library_id: *const c_char,
    page: i32,
    page_size: i32,
    query: *const c_char,
) -> *mut c_char {
    guard("dv_items", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(library_id) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null library id".into())));
        };
        let opts = read_query(query);
        reply(h.inner.items(&id, page, page_size, &opts))
    })
}

#[no_mangle]
pub extern "C" fn dv_children(
    handle: *mut SourceHandle,
    parent_id: *const c_char,
    page: i32,
    page_size: i32,
    query: *const c_char,
) -> *mut c_char {
    guard("dv_children", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(parent_id) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null parent id".into())));
        };
        let opts = read_query(query);
        reply(h.inner.children(&id, page, page_size, &opts))
    })
}

#[no_mangle]
pub extern "C" fn dv_records(handle: *mut SourceHandle) -> *mut c_char {
    guard("dv_records", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<Vec<PlayRecord>>(Err(MediaError::Other("null handle".into())));
        };
        reply(h.inner.records())
    })
}

#[no_mangle]
pub extern "C" fn dv_report_progress(
    handle: *mut SourceHandle,
    item_id: *const c_char,
    position: i64,
    duration: i64,
) -> *mut c_char {
    guard("dv_report_progress", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        reply(h.inner.report_progress(&id, position, duration))
    })
}

#[no_mangle]
pub extern "C" fn dv_report_stopped(
    handle: *mut SourceHandle,
    item_id: *const c_char,
    position: i64,
    duration: i64,
) -> *mut c_char {
    guard("dv_report_stopped", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        reply(h.inner.report_stopped(&id, position, duration))
    })
}

/// 判定 Dolby Vision P7 是 FEL 还是 MEL。
///
/// `url` 是播放直链（http(s)）或本地路径；`headers_json` 是
/// `[{"name":..,"value":..}]`，网络源带上鉴权头；`proxy` 是用户设的 HTTP 代理。
/// 只读码流前缀（8 MB），找到 RPU 就返回，找不到返回 ok=false。
#[no_mangle]
pub extern "C" fn dv_probe_dovi(
    url: *const c_char,
    headers_json: *const c_char,
    proxy: *const c_char,
) -> *mut c_char {
    guard("dv_probe_dovi", || {
        let Some(url) = read_cstr(url) else {
            return reply::<crate::dovi::DoviInfo>(Err(MediaError::Other("null url".into())));
        };
        let headers: Vec<crate::models::HttpHeader> = read_cstr(headers_json)
            .and_then(|text| serde_json::from_str(&text).ok())
            .unwrap_or_default();
        let proxy = read_cstr(proxy).unwrap_or_default();

        reply(crate::dovi::probe(&url, &headers, &proxy))
    })
}

/// 条目详情：背景图、简介、季集数、播放入口。
#[no_mangle]
pub extern "C" fn dv_item_detail(handle: *mut SourceHandle, item_id: *const c_char) -> *mut c_char {
    guard("dv_item_detail", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<MediaDetail>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<MediaDetail>(Err(MediaError::Other("null item id".into())));
        };
        reply(h.inner.detail(&id))
    })
}

/// 取播放源：直链 + 必须的请求头 + 续播点 + 音轨/字幕轨。
#[no_mangle]
pub extern "C" fn dv_play_source(handle: *mut SourceHandle, item_id: *const c_char) -> *mut c_char {
    guard("dv_play_source", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<PlaySource>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<PlaySource>(Err(MediaError::Other("null item id".into())));
        };
        reply(h.inner.play_source(&id))
    })
}

/// 图片（海报）地址与鉴权头。
#[no_mangle]
pub extern "C" fn dv_image_source(handle: *mut SourceHandle, path: *const c_char) -> *mut c_char {
    guard("dv_image_source", || {
        let Some(h) = (unsafe { handle.as_mut() }) else {
            return reply::<ImageSource>(Err(MediaError::Other("null handle".into())));
        };
        let Some(p) = read_cstr(path) else {
            return reply::<ImageSource>(Err(MediaError::Other("null image path".into())));
        };
        reply(h.inner.image_source(&p))
    })
}

// —— 聚合层（多源合并）——
//
// 界面只跟 hub 打交道：id 都是 `<sourceId>:<itemId>`，图片路径同理。
// 读写函数都用 `*const`：海报是并发加载的，不能同时造出多个 `&mut`。

/// 聚合句柄：持有 0..N 个已登录的媒体源。
pub struct HubHandle {
    /// 同一句柄会被 UI、海报线程、进度上报并发调用。
    ///
    /// 以前是 `Mutex<MediaHub>`：所有查询（连海报寻址）都排成一条队，后台预取
    /// 一次列表就能把详情页挡住半秒。查询只读 `entries`，用读锁并发进出；
    /// 只有添加源会改它，才需要写锁。
    inner: std::sync::RwLock<MediaHub>,
    /// 列表类请求（`items` / `children`）：服务端固定开销大，限 2 路。
    lists: Gate,
    /// 其它查询：详情、媒体信息、海报寻址等，限 8 路。
    queries: Gate,
    /// 当前应用数据目录；用于把播放进度同时写入统一的 G2 观看记录。
    data_dir: std::sync::Mutex<String>,
    /// 每条目最近一次写 WatchRecord 的时间：播放中进度上报很密，磁盘写入节流。
    watch_writes: std::sync::Mutex<std::collections::HashMap<String, i64>>,
}

/// 自定义源的线路后缀（`!` + 编码的线路 id）只影响解析：统一观看记录的
/// 进度、续播和删除都按播放单元（去后缀的 ID）操作，与源自身记录同口径
/// （`custom::dvplayer::play_unit`）。其它源类型原样返回。
fn play_unit_qualified<'a>(item_id: &'a str, kind: Option<&'static str>) -> std::borrow::Cow<'a, str> {
    if kind != Some("custom") {
        return std::borrow::Cow::Borrowed(item_id);
    }
    let Some((source, raw)) = item_id.split_once(':') else {
        return std::borrow::Cow::Borrowed(item_id);
    };
    let unit = crate::custom::dvplayer::play_unit(raw);
    if unit.len() == raw.len() {
        std::borrow::Cow::Borrowed(item_id)
    } else {
        std::borrow::Cow::Owned(format!("{source}:{unit}"))
    }
}

impl HubHandle {
    fn read(&self) -> std::sync::RwLockReadGuard<'_, MediaHub> {
        self.inner
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// 读锁内只复制浅快照（entries + 共享缓存句柄），立刻放锁。
    /// 后续所有联网 / 磁盘工作都在快照上做，不再让读锁覆盖网络 I/O。
    fn snapshot(&self) -> MediaHub {
        self.read().snapshot()
    }

    fn set_data_dir(&self, dir: &str) {
        if dir.trim().is_empty() {
            return;
        }
        let mut guard = self.data_dir.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        if guard.is_empty() {
            *guard = dir.trim().to_owned();
        }
    }

    fn current_data_dir(&self) -> String {
        self.data_dir.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).clone()
    }

    /// 播放器只调用旧 report_progress 时，也生成按内容/来源可合并的观看事件；
    /// 写失败不影响旧源自己的进度保存。
    fn record_watch(
        &self,
        item_id: &str,
        position: i64,
        duration: i64,
        finished: bool,
        reset: bool,
        force: bool,
    ) {
        let dir = self.current_data_dir();
        if dir.is_empty() {
            return;
        }
        let now = crate::sync::state::now_ms();
        if !force {
            let mut writes = self.watch_writes.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            if writes.get(item_id).is_some_and(|last| now.saturating_sub(*last) < 10_000) {
                return;
            }
            writes.insert(item_id.to_owned(), now);
        }
        let (source, _) = item_id.split_once(':').unwrap_or(("", item_id));
        // 服务端媒体源以服务器进度为准，不写本地统一观看记录。
        let hub = self.snapshot();
        let kind = hub.source_kind(source);
        if !kind.is_some_and(crate::hub::local_progress_kind) {
            return;
        }
        // 自定义源的线路后缀（`!` + 编码的线路 id）只影响解析：进度上报、
        // 续播和删除都按播放单元（去后缀的 ID）操作，统一观看记录必须与
        // 源自身记录同口径，否则删除记录后带线路后缀的旧进度事件会被
        // 合并回列表（记录「复活」）。
        let qualified = play_unit_qualified(item_id, kind);
        let (_, unit) = qualified.split_once(':').unwrap_or(("", qualified.as_ref()));
        let identity = hub.content_identity(&qualified);
        let duration_ms = (duration.max(0) as u64).saturating_mul(1000);
        let record = crate::sync::watch::WatchUpdate {
            content_key: identity.content_key,
            variant_key: crate::sync::watch::variant_for_duration(duration_ms),
            position_ms: if reset { 0 } else { (position.max(0) as u64).saturating_mul(1000) },
            duration_ms,
            finished: finished && !reset,
            reset,
            origin_source_uid: source.to_owned(),
            origin_item_id: unit.to_owned(),
            title: identity.title,
            series_title: identity.series_title,
            season: identity.season,
            episode: identity.episode,
        };
        let device = crate::sync::watch::device_id(std::path::Path::new(&dir));
        let _ = crate::sync::watch::update(
            std::path::Path::new(&dir),
            &device,
            record,
            now,
        );
    }

    fn mark_watch_watched(&self, item_id: &str, watched: bool) {
        let dir = self.current_data_dir();
        if dir.is_empty() {
            return;
        }
        let (source, _) = item_id.split_once(':').unwrap_or(("", item_id));
        let hub = self.snapshot();
        if !hub
            .source_kind(source)
            .is_some_and(crate::hub::local_progress_kind)
        {
            return;
        }
        let detail = hub.detail(item_id).ok();
        let Some(detail) = detail else { return };
        let Some(tmdb) = detail.tmdb_id.as_deref().map(str::trim).filter(|value| !value.is_empty()) else {
            return;
        };
        let prefixes = match detail.kind {
            crate::models::MediaKind::Series => vec![format!("tmdb:tv:{tmdb}:")],
            crate::models::MediaKind::Season => detail
                .season_number
                .filter(|season| *season > 0)
                .map(|season| vec![format!("tmdb:tv:{tmdb}:s{season}:")])
                .unwrap_or_default(),
            crate::models::MediaKind::Episode => match (detail.season_number, detail.episode_number) {
                (Some(season), Some(episode)) if season > 0 && episode > 0 => {
                    vec![format!("tmdb:tv:{tmdb}:s{season}:e{episode}")]
                }
                _ => Vec::new(),
            },
            _ => Vec::new(),
        };
        if prefixes.is_empty() {
            return;
        }
        let now = crate::sync::state::now_ms();
        let device = crate::sync::watch::device_id(std::path::Path::new(&dir));
        let _ = crate::sync::watch::mark_watched_prefixes(
            std::path::Path::new(&dir),
            &device,
            &prefixes,
            watched,
            now,
        );
    }

    /// 本地/STRM/网盘源的续播起点以统一观看记录为准；服务端源保持服务器进度。
    fn apply_watch_resume(&self, item_id: &str, play: &mut PlaySource) {
        let dir = self.current_data_dir();
        if dir.is_empty() {
            return;
        }
        let source_id = item_id.split_once(':').map(|(source, _)| source).unwrap_or("");
        let (identity, local_source) = {
            let hub = self.snapshot();
            let kind = hub.source_kind(source_id);
            (
                // 自定义源按播放单元查续播点：进度写入与删除都去掉了线路后缀，
                // 这里保持同口径，换一条线路重新打开也能接着播。
                hub.content_identity(&play_unit_qualified(item_id, kind)),
                kind.is_some_and(crate::hub::local_progress_kind),
            )
        };
        if !local_source {
            return;
        }
        let duration_ms = play.duration_seconds.saturating_mul(1000);
        let Ok(Some(record)) = crate::sync::watch::resume_position(
            std::path::Path::new(&dir),
            &identity.content_key,
            duration_ms,
        ) else {
            return;
        };
        if record.reset || record.finished {
            play.position_seconds = 0;
            return;
        }
        if record.position_ms == 0 {
            return;
        }
        if play.duration_seconds == 0 && record.duration_ms > 0 {
            play.duration_seconds = record.duration_ms / 1000;
        }
        let mut position = record.position_ms / 1000;
        if play.duration_seconds > 0 {
            position = position.min(play.duration_seconds);
        }
        play.position_seconds = position;
    }

    /// 把同步来的统一观看记录并入继续观看列表；只补充/更新本机负责进度的源，
    /// 服务端源的记录仍由服务器返回结果决定。
    fn merge_watch_records(&self, records: &mut Vec<PlayRecord>) {
        let dir = self.current_data_dir();
        if dir.is_empty() {
            return;
        }
        let Ok(watches) = crate::sync::watch::list(std::path::Path::new(&dir)) else {
            return;
        };
        let hub = self.snapshot();
        for record in watches {
            if record.origin_source_uid.is_empty() || record.origin_item_id.is_empty() {
                continue;
            }
            let Some(kind) = hub.source_kind(&record.origin_source_uid) else {
                continue;
            };
            if !crate::hub::local_progress_kind(kind) {
                continue;
            }
            // 旧版本客户端可能写入带线路后缀的进度事件（自定义多线路源）；
            // 归一回播放单元，与删除事件、源自身记录对齐，否则删除记录后
            // 这条旧进度事件会被合并回列表。
            let origin_item_id = if kind == "custom" {
                crate::custom::dvplayer::play_unit(&record.origin_item_id)
            } else {
                record.origin_item_id.as_str()
            };
            let item_id = format!("{}:{}", record.origin_source_uid, origin_item_id);
            let event_seconds = record.event_at_ms / 1000;
            if record.reset || record.finished {
                records.retain(|existing| {
                    !(existing.item_id == item_id
                        && existing.last_played.unwrap_or(0) <= event_seconds)
                });
                continue;
            }
            if record.position_ms == 0 {
                continue;
            }
            let position = record.position_ms / 1000;
            let duration = record.duration_ms / 1000;
            if let Some(existing) = records.iter_mut().find(|existing| existing.item_id == item_id) {
                let existing_duration_ms = existing.duration_seconds.saturating_mul(1000);
                if record.event_at_ms >= existing.last_played.unwrap_or(0).saturating_mul(1000)
                    && record.compatible(existing_duration_ms)
                {
                    existing.position_seconds = position;
                    if duration > 0 {
                        existing.duration_seconds = duration;
                    }
                    existing.last_played = Some(event_seconds.max(1));
                }
            } else {
                records.push(PlayRecord {
                    item_id,
                    title: if record.title.is_empty() {
                        origin_item_id.to_owned()
                    } else {
                        record.title.clone()
                    },
                    source_id: record.origin_source_uid.clone(),
                    series_title: (!record.series_title.is_empty()).then(|| record.series_title.clone()),
                    parent_id: None,
                    series_id: None,
                    season_number: (record.season > 0).then_some(record.season as i32),
                    episode_number: (record.episode > 0).then_some(record.episode as i32),
                    poster_path: None,
                    backdrop_path: None,
                    position_seconds: position,
                    duration_seconds: duration,
                    last_played: (record.event_at_ms > 0).then_some(event_seconds.max(1)),
                });
            }
        }
        records.sort_by(|a, b| b.last_played.unwrap_or(0).cmp(&a.last_played.unwrap_or(0)));
    }

    fn write(&self) -> std::sync::RwLockWriteGuard<'_, MediaHub> {
        self.inner
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

/// 计数闸门：std 没有稳定的 `Semaphore`，用 Mutex + Condvar 凑一个。
///
/// 放开并发不等于无限并发：飞牛的 `/item/list` 实测 4 个一起打时单请求从
/// 0.8s 涨到 2.0s，列表请求反而更慢。所以列表类和其它查询分开限流。
/// hub 的逐源收集（`COLLECT_CONCURRENCY`）也用这个闸门。
pub(crate) struct Gate {
    limit: usize,
    active: std::sync::Mutex<usize>,
    idle: std::sync::Condvar,
}

impl Gate {
    pub(crate) const fn new(limit: usize) -> Self {
        Self {
            limit,
            active: std::sync::Mutex::new(0),
            idle: std::sync::Condvar::new(),
        }
    }

    pub(crate) fn enter(&self) -> GateGuard<'_> {
        let mut active = self
            .active
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        while *active >= self.limit {
            active = self
                .idle
                .wait(active)
                .unwrap_or_else(|poisoned| poisoned.into_inner());
        }
        *active += 1;
        GateGuard(self)
    }

    /// 当前占用的槽位数。hub 的重试单测用它断言「退避期间不占槽」。
    #[cfg(test)]
    pub(crate) fn active(&self) -> usize {
        *self
            .active
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

pub(crate) struct GateGuard<'a>(&'a Gate);

impl Drop for GateGuard<'_> {
    fn drop(&mut self) {
        let mut active = self
            .0
            .active
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *active = active.saturating_sub(1);
        self.0.idle.notify_one();
    }
}

/// 列表类（`/item/list`）并发上限：再多服务器会互相拖慢。
const LIST_CONCURRENCY: usize = 2;
/// 其它查询（详情 / 媒体信息 / 海报寻址）并发上限。
const QUERY_CONCURRENCY: usize = 8;

/// 新建一个空的聚合句柄（还没有源）。
#[no_mangle]
pub extern "C" fn dv_hub_new() -> *mut HubHandle {
    catch_unwind(AssertUnwindSafe(|| {
        Box::into_raw(Box::new(HubHandle {
            inner: std::sync::RwLock::new(MediaHub::new()),
            lists: Gate::new(LIST_CONCURRENCY),
            queries: Gate::new(QUERY_CONCURRENCY),
            data_dir: std::sync::Mutex::new(String::new()),
            watch_writes: std::sync::Mutex::new(std::collections::HashMap::new()),
        }))
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "C" fn dv_hub_free(handle: *mut HubHandle) {
    if !handle.is_null() {
        unsafe {
            drop(Box::from_raw(handle));
        }
    }
}

/// 添加并登录一个源。config 同 `dv_source_create`。
///
/// 单个源失败不影响已经加进来的源；调用方按返回值决定提示。
#[no_mangle]
pub extern "C" fn dv_hub_add(handle: *mut HubHandle, config: *const c_char) -> *mut c_char {
    guard("dv_hub_add", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };

        let Some(json) = read_cstr(config) else {
            return reply::<()>(Err(MediaError::Other("null config".into())));
        };

        let parsed: SourceConfig = match serde_json::from_str(&json) {
            Ok(parsed) => parsed,
            Err(err) => {
                return reply::<()>(Err(MediaError::Other(format!("config 解析失败：{err}"))));
            }
        };
        h.set_data_dir(&parsed.data_dir);

        // 登录是网络操作（慢源可能几十秒）：放在写锁外面，别让查询排队等它。
        let mut source = match crate::sources::create(&parsed) {
            Some(source) => source,
            None => {
                return reply::<()>(Err(MediaError::Other(format!(
                    "不支持的源类型：{}",
                    parsed.kind
                ))));
            }
        };
        if let Err(err) = source.login() {
            return reply::<()>(Err(err));
        }
        h.write().push_source(&parsed.id, source);

        reply(Ok(serde_json::json!({
            "id": parsed.id,
            "name": parsed.name,
            "kind": parsed.kind,
        })))
    })
}

/// 并行添加并登录多个源。config 是 `SourceConfig` 的 JSON 数组。
///
/// 每个源一个线程建连，全部结束后按数组顺序返回结果（`ok` / `error` / `ms`）。
/// 单个源失败不影响其它源。
#[no_mangle]
pub extern "C" fn dv_hub_add_many(handle: *mut HubHandle, configs: *const c_char) -> *mut c_char {
    guard("dv_hub_add_many", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<crate::hub::SourceConnect>>(Err(MediaError::Other(
                "null handle".into(),
            )));
        };

        let Some(json) = read_cstr(configs) else {
            return reply::<Vec<crate::hub::SourceConnect>>(Err(MediaError::Other(
                "null configs".into(),
            )));
        };

        let parsed: Vec<SourceConfig> = match serde_json::from_str(&json) {
            Ok(parsed) => parsed,
            Err(err) => {
                return reply::<Vec<crate::hub::SourceConnect>>(Err(MediaError::Other(
                    format!("configs 解析失败：{err}"),
                )));
            }
        };
        if let Some(dir) = parsed.iter().map(|config| config.data_dir.as_str()).find(|dir| !dir.trim().is_empty()) {
            h.set_data_dir(dir);
        }

        // 和流式版本一样逐条挂：即便调用方不等回调，查询也不用整轮连完才通。
        let results = crate::hub::connect_many(&parsed, |config, result, _info| {
            if let Ok(source) = result {
                h.write().push_source(&config.id, source);
            }
        });

        reply(Ok(results))
    })
}

/// 单个源连完之后立刻回调一次。参数是 `SourceConnect` 的 JSON 和调用方的 user_data。
///
/// 回调可能从多个建连线程同时进来，实现方要自己保证线程安全
/// （C# 用 GCHandle 固定委托并转 UI 线程，Swift 用 box + Task @MainActor）。
pub type HubConnectCallback = extern "C" fn(*const c_char, *mut c_void);

/// 并行添加并登录多个源，**每连完一个就回调一次**，最后返回完整结果数组。
///
/// 和 `dv_hub_add_many` 相同，只是界面不用等最慢的那个才更新状态。
#[no_mangle]
pub extern "C" fn dv_hub_add_many_stream(
    handle: *mut HubHandle,
    configs: *const c_char,
    callback: Option<HubConnectCallback>,
    user_data: *mut c_void,
) -> *mut c_char {
    guard("dv_hub_add_many_stream", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<crate::hub::SourceConnect>>(Err(MediaError::Other(
                "null handle".into(),
            )));
        };

        let Some(json) = read_cstr(configs) else {
            return reply::<Vec<crate::hub::SourceConnect>>(Err(MediaError::Other(
                "null configs".into(),
            )));
        };

        let parsed: Vec<SourceConfig> = match serde_json::from_str(&json) {
            Ok(parsed) => parsed,
            Err(err) => {
                return reply::<Vec<crate::hub::SourceConnect>>(Err(MediaError::Other(
                    format!("configs 解析失败：{err}"),
                )));
            }
        };
        if let Some(dir) = parsed.iter().map(|config| config.data_dir.as_str()).find(|dir| !dir.trim().is_empty()) {
            h.set_data_dir(dir);
        }

        // *mut c_void 不是 Send/Sync，转成 usize 才能在多线程闭包里用。
        let user = user_data as usize;
        let emit = |info: crate::hub::SourceConnect| {
            let Some(cb) = callback else {
                return;
            };
            let Ok(text) = serde_json::to_string(&info) else {
                return;
            };
            let Ok(cstr) = CString::new(text) else {
                return;
            };
            cb(cstr.as_ptr(), user as *mut c_void);
        };

        // 每连好一个就立刻挂进 hub（只持锁推一条），再通知界面。
        // 以前整个调用期间都拿着 `Mutex<MediaHub>`：首页明明已经有一个源连上了，
        // 所有查询也要等最慢的那个超时才返回，界面只能一直转圈。
        let results = crate::hub::connect_many(&parsed, |config, result, info| {
            if info.offline_index {
                if let Some(source) = sources::create(&config) {
                    h.write().push_offline_index(&config.id, source);
                }
            } else if let Ok(source) = result {
                h.write().push_source(&config.id, source);
            }
            emit(info);
        });

        reply(Ok(results))
    })
}

/// 已连接的源，用于设置页显示状态。
#[no_mangle]
pub extern "C" fn dv_hub_sources(handle: *const HubHandle) -> *mut c_char {
    guard("dv_hub_sources", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<crate::hub::SourceInfo>(Err(MediaError::Other("null handle".into())));
        };
        reply(Ok(h.read().sources()))
    })
}

/// 旧接口保留宽松解析：空指针或非法 JSON 都使用默认查询。
fn read_query(ptr: *const c_char) -> ListQuery {
    read_cstr(ptr)
        .and_then(|text| serde_json::from_str(&text).ok())
        .unwrap_or_default()
}

fn invalid_query() -> MediaError {
    MediaError::Custom {
        code: "INVALID_REQUEST".into(),
        message: "筛选参数不是合法 JSON".into(),
        retryable: false,
    }
}

/// v2 scoped 接口只把空指针和空字符串视为未传；非空非法 JSON 必须显式失败。
fn read_query_strict(ptr: *const c_char) -> std::result::Result<ListQuery, MediaError> {
    if ptr.is_null() {
        return Ok(ListQuery::default());
    }
    let text = read_cstr(ptr).ok_or_else(invalid_query)?;
    if text.is_empty() {
        return Ok(ListQuery::default());
    }
    serde_json::from_str(&text).map_err(|_| invalid_query())
}

#[no_mangle]
pub extern "C" fn dv_hub_source_libraries(handle: *const HubHandle, source_id: *const c_char) -> *mut c_char {
    guard("dv_hub_source_libraries", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<MediaLibrary>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(source_id) else {
            return reply::<Vec<MediaLibrary>>(Err(MediaError::Other("null source id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.source_libraries(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_libraries(handle: *const HubHandle) -> *mut c_char {
    guard("dv_hub_libraries", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<MediaLibrary>>(Err(MediaError::Other("null handle".into())));
        };
        let _gate = h.queries.enter();
        // 读锁内只抄快照、放锁再联网：读锁覆盖网络会把建连 push_source 要的
        // 写锁 convoy 卡住，服务器卡片一直「正在连接…」（见 entries_snapshot）。
        let snap = h.read().entries_snapshot();
        reply(MediaHub::libraries_on(&snap))
    })
}

/// 媒体库列表 + 各源读取失败原因（[`dv_hub_libraries`] 会跳过失败源，
/// 这里把失败源 id 与原因一并带回，供界面解释「已连接但没内容」）。
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct LibrariesDetailed {
    libraries: Vec<MediaLibrary>,
    errors: Vec<SourceFailure>,
}

#[no_mangle]
pub extern "C" fn dv_hub_libraries_detailed(handle: *const HubHandle) -> *mut c_char {
    guard("dv_hub_libraries_detailed", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<LibrariesDetailed>(Err(MediaError::Other("null handle".into())));
        };
        let _gate = h.queries.enter();
        // 读锁内只抄快照、放锁再联网（见 dv_hub_libraries 的注释）。
        let snap = h.read().entries_snapshot();
        reply(
            MediaHub::libraries_with_errors_on(&snap)
                .map(|(libraries, errors)| LibrariesDetailed { libraries, errors }),
        )
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_items(
    handle: *const HubHandle,
    library_id: *const c_char,
    page: i32,
    page_size: i32,
    query: *const c_char,
) -> *mut c_char {
    guard("dv_hub_items", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(library_id) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null library id".into())));
        };
        let opts = read_query(query);
        let _gate = h.lists.enter();
        let hub = h.snapshot();
        reply(hub.items(&id, page, page_size, &opts))
    })
}

/// 随机播放：库顶层条目里均匀随机挑一条可播的（见 [`MediaHub::shuffle_pick`]）。
#[no_mangle]
pub extern "C" fn dv_hub_shuffle_pick(
    handle: *const HubHandle,
    library_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_shuffle_pick", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<MediaItem>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(library_id) else {
            return reply::<MediaItem>(Err(MediaError::Other("null library id".into())));
        };
        let _gate = h.lists.enter();
        let hub = h.snapshot();
        reply(hub.shuffle_pick(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_discover(handle: *const HubHandle, payload: *const c_char) -> *mut c_char {
    guard("dv_hub_discover", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<serde_json::Value>(Err(MediaError::Other("null handle".into())));
        };
        let Some(q) = read_cstr(payload) else {
            return reply::<serde_json::Value>(Err(MediaError::Other("null query".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.discover(&q))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_search(handle: *const HubHandle, query: *const c_char) -> *mut c_char {
    guard("dv_hub_search", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(q) = read_cstr(query) else {
            return reply::<Vec<MediaItem>>(Err(MediaError::Other("null query".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.search(&q))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_current_versions(handle: *const HubHandle, item_id: *const c_char) -> *mut c_char {
    guard("dv_hub_current_versions", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<ItemSource>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<Vec<ItemSource>>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.current_versions(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_item_sources(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_item_sources", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<ItemSource>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<Vec<ItemSource>>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.item_sources(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_children(
    handle: *const HubHandle,
    parent_id: *const c_char,
    page: i32,
    page_size: i32,
    query: *const c_char,
) -> *mut c_char {
    guard("dv_hub_children", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(parent_id) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null parent id".into())));
        };
        let opts = read_query(query);
        let _gate = h.lists.enter();
        let hub = h.snapshot();
        reply(hub.children(&id, page, page_size, &opts))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_live_programmes(
    handle: *const HubHandle,
    channel_id: *const c_char,
    refresh: i32,
) -> *mut c_char {
    guard("dv_hub_live_programmes", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<crate::models::LiveProgramme>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(channel_id) else {
            return reply::<Vec<crate::models::LiveProgramme>>(Err(MediaError::Other("null channel id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.live_programmes(&id, refresh != 0))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_genres(handle: *const HubHandle, scope_id: *const c_char) -> *mut c_char {
    guard("dv_hub_genres", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<Genre>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(scope_id) else {
            return reply::<Vec<Genre>>(Err(MediaError::Other("null scope id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.genres(&id))
    })
}

/// 自定义源 v2 首页：只取 source_id 指定的已连接源，返回的 ID 已带源前缀。
#[no_mangle]
pub extern "C" fn dv_hub_custom_home(handle: *const HubHandle, source_id: *const c_char) -> *mut c_char {
    guard("dv_hub_custom_home", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<crate::models::HomeFeed>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(source_id) else {
            return reply::<crate::models::HomeFeed>(Err(MediaError::Other("null source id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.custom_home(&id))
    })
}

/// 自定义源 v2 动态筛选定义；没有此能力的源返回错误而不是空数组。
#[no_mangle]
pub extern "C" fn dv_hub_custom_filters(handle: *const HubHandle, source_id: *const c_char) -> *mut c_char {
    guard("dv_hub_custom_filters", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<crate::models::FilterDefinition>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(source_id) else {
            return reply::<Vec<crate::models::FilterDefinition>>(Err(MediaError::Other("null source id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.custom_filters(&id))
    })
}

/// 带浏览范围和已选条件的自定义源筛选定义；旧 dv_hub_custom_filters 保持 ABI 不变。
#[no_mangle]
pub extern "C" fn dv_hub_custom_filters_scoped(
    handle: *const HubHandle,
    source_id: *const c_char,
    scope_id: *const c_char,
    query: *const c_char,
) -> *mut c_char {
    guard("dv_hub_custom_filters_scoped", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<crate::models::FilterDefinition>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(source_id) else {
            return reply::<Vec<crate::models::FilterDefinition>>(Err(MediaError::Other("null source id".into())));
        };
        let scope = read_cstr(scope_id);
        let opts = match read_query_strict(query) {
            Ok(opts) => opts,
            Err(err) => return reply::<Vec<crate::models::FilterDefinition>>(Err(err)),
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.custom_filters_scoped(&id, scope.as_deref(), &opts))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_detail(handle: *const HubHandle, item_id: *const c_char) -> *mut c_char {
    guard("dv_hub_detail", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<MediaDetail>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<MediaDetail>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.detail(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_person_works(
    handle: *const HubHandle,
    person_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_person_works", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(person_id) else {
            return reply::<Vec<MediaItem>>(Err(MediaError::Other("null person id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.person_works(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_people(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_people", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<Person>>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<Vec<Person>>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.people(&id))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_media_info(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_media_info", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<MediaInfo>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<MediaInfo>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.media_info(&id))
    })
}

/// 详情页一次取全：媒体信息 + 播放源（续播点）。
#[no_mangle]
pub extern "C" fn dv_hub_media_bundle(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_media_bundle", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<MediaBundle>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<MediaBundle>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.media_bundle(&id))
    })
}

/// 播放页一次取全：媒体信息 + 播放源（续播点）。
///
/// 与 `dv_hub_media_bundle` 同一份响应，但播放源套用统一观看记录的续播点
/// （与 `dv_hub_play_source` 同口径），移动端播放页用它可以少发一轮请求。
#[no_mangle]
pub extern "C" fn dv_hub_play_bundle(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_play_bundle", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<MediaBundle>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<MediaBundle>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        let mut bundle = hub.media_bundle(&id);
        if let Ok(bundle) = bundle.as_mut() {
            if let Some(source) = bundle.play.as_mut() {
                h.apply_watch_resume(&id, source);
            }
        }
        reply(bundle)
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_play_source(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_play_source", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<PlaySource>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<PlaySource>(Err(MediaError::Other("null item id".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        let mut play = hub.play_source(&id);
        if let Ok(source) = play.as_mut() {
            h.apply_watch_resume(&id, source);
        }
        reply(play)
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_report_progress(
    handle: *const HubHandle,
    item_id: *const c_char,
    position: i64,
    duration: i64,
) -> *mut c_char {
    guard("dv_hub_report_progress", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        let finished = duration > 0
            && position.max(0).saturating_mul(100) >= duration.saturating_mul(95);
        h.record_watch(&id, position, duration, finished, false, finished);
        let hub = h.snapshot();
        let result = hub.report_progress(&id, position, duration);
        reply(result)
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_report_stopped(
    handle: *const HubHandle,
    item_id: *const c_char,
    position: i64,
    duration: i64,
) -> *mut c_char {
    guard("dv_hub_report_stopped", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        let finished = duration > 0
            && position.max(0).saturating_mul(100) >= duration.saturating_mul(95);
        h.record_watch(&id, position, duration, finished, false, true);
        let hub = h.snapshot();
        let result = hub.report_stopped(&id, position, duration);
        reply(result)
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_set_favorite(
    handle: *const HubHandle,
    item_id: *const c_char,
    favorite: i32,
) -> *mut c_char {
    guard("dv_hub_set_favorite", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        let hub = h.snapshot();
        reply(hub.set_favorite(&id, favorite != 0))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_set_watched(
    handle: *const HubHandle,
    item_id: *const c_char,
    watched: i32,
) -> *mut c_char {
    guard("dv_hub_set_watched", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        let watched = watched != 0;
        h.record_watch(&id, 0, 0, watched, !watched, true);
        h.mark_watch_watched(&id, watched);
        let hub = h.snapshot();
        let result = hub.set_watched(&id, watched);
        reply(result)
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_remove_record(
    handle: *const HubHandle,
    item_id: *const c_char,
) -> *mut c_char {
    guard("dv_hub_remove_record", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<()>(Err(MediaError::Other("null handle".into())));
        };
        let Some(id) = read_cstr(item_id) else {
            return reply::<()>(Err(MediaError::Other("null item id".into())));
        };
        h.record_watch(&id, 0, 0, false, true, true);
        let hub = h.snapshot();
        let result = hub.remove_play_record(&id);
        reply(result)
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_favorites(
    handle: *const HubHandle,
    page: i32,
    page_size: i32,
) -> *mut c_char {
    guard("dv_hub_favorites", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Paged<MediaItem>>(Err(MediaError::Other("null handle".into())));
        };
        let _gate = h.queries.enter();
        // 读锁内只抄快照、放锁再联网（见 dv_hub_libraries 的注释）。
        let snap = h.read().entries_snapshot();
        reply(MediaHub::favorites_on(&snap, page, page_size))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_records(handle: *const HubHandle) -> *mut c_char {
    guard("dv_hub_records", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<Vec<PlayRecord>>(Err(MediaError::Other("null handle".into())));
        };
        let _gate = h.queries.enter();
        // 读锁内只抄快照、放锁再联网（见 dv_hub_libraries 的注释）；
        // merge_watch_records 之后另取读锁读磁盘，此时第一把读锁已释放，无递归。
        let snap = h.read().entries_snapshot();
        let records = MediaHub::records_on(&snap);
        match records {
            Ok(mut records) => {
                h.merge_watch_records(&mut records);
                reply(Ok(records))
            }
            Err(error) => reply::<Vec<PlayRecord>>(Err(error)),
        }
    })
}

/// 带显示宽度的图片地址（像素）。`width <= 0` 等同旧接口。
#[no_mangle]
pub extern "C" fn dv_hub_image_source_w(
    handle: *const HubHandle,
    path: *const c_char,
    width: i32,
) -> *mut c_char {
    guard("dv_hub_image_source_w", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<ImageSource>(Err(MediaError::Other("null handle".into())));
        };
        let Some(p) = read_cstr(path) else {
            return reply::<ImageSource>(Err(MediaError::Other("null image path".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.image_source_sized(&p, width.max(0) as u32))
    })
}

#[no_mangle]
pub extern "C" fn dv_hub_image_source(
    handle: *const HubHandle,
    path: *const c_char,
) -> *mut c_char {
    guard("dv_hub_image_source", || {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return reply::<ImageSource>(Err(MediaError::Other("null handle".into())));
        };
        let Some(p) = read_cstr(path) else {
            return reply::<ImageSource>(Err(MediaError::Other("null image path".into())));
        };
        let _gate = h.queries.enter();
        let hub = h.snapshot();
        reply(hub.image_source(&p))
    })
}

/// 版本号，便于各端确认加载的是新库。
#[no_mangle]
pub extern "C" fn dv_version() -> *mut c_char {
    write_json(&Envelope::ok(env!("CARGO_PKG_VERSION")))
}

/// 三端共享的界面规格（尺寸 + 五级字号）。
///
/// 各端启动时读一次，别把 300×150 / 16 / 12.5 这类数字抄进各自源码——
/// 抄一份就多一处会漂移的地方。
#[no_mangle]
pub extern "C" fn dv_ui_layout() -> *mut c_char {
    write_json(&Envelope::ok(crate::layout::Layout::default()))
}

// —— Plex 网页登录 ——
//
// Plex 没有「用户名 + 密码」接口，账号授权只能在 Plex 官方页面完成。这三个
// 函数把 PIN 流程封在核心：`dv_plex_login_start` 给出浏览器地址，UI 打开它、
// 然后按 `poll_after_ms` 反复调 `dv_plex_login_poll`，授权成功后一次拿到
// 账号可见的服务器（地址 + token），直接拼成普通的 Plex 源配置。
//
// 设备密钥只在进程内存里，不落盘：进程重启就重新登录一次，不存在「本机残留
// 密钥被当成已登录」的状态。

/// 进程内唯一的登录会话表。
fn plex_login() -> &'static crate::sources::plex::login::Login {
    static LOGIN: std::sync::LazyLock<crate::sources::plex::login::Login> =
        std::sync::LazyLock::new(Default::default);
    &LOGIN
}

/// Plex 登录的错误码是字符串（`SESSION_UNKNOWN` / `RATE_LIMITED`…），而通用
/// `Envelope::code` 是 i64。这三个接口单独输出，把 code 作为字符串带给界面，
/// 不改动其它 `dv_*` 调用的既有语义。
fn plex_reply(result: Result<serde_json::Value, crate::sources::plex::error::ApiError>) -> *mut c_char {
    let text = match result {
        Ok(data) => serde_json::json!({"ok": true, "data": data}),
        Err(error) => serde_json::json!({
            "ok": false,
            "error": error.message(),
            "code": error.code,
            "retryable": error.is_retryable(),
        }),
    };
    CString::new(text.to_string())
        .map(|value| value.into_raw())
        .unwrap_or(ptr::null_mut())
}

/// 开始登录。参数 `{"deviceName":"DV Player"}`，返回 `{"session":"…","authUrl":"…"}`。
#[no_mangle]
pub extern "C" fn dv_plex_login_start(config: *const c_char) -> *mut c_char {
    guard("dv_plex_login_start", || {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Start {
            #[serde(default = "default_device_name")]
            device_name: String,
        }
        fn default_device_name() -> String { "DV Player".to_owned() }

        let device = match read_cstr(config) {
            Some(json) => match serde_json::from_str::<Start>(&json) {
                Ok(parsed) => parsed.device_name,
                Err(_) => "".to_owned(),
            },
            None => default_device_name(),
        };
        plex_reply(plex_login().start(&device).map(|(session, auth_url)| {
            serde_json::json!({"session":session,"authUrl":auth_url,"pollAfterMs":2000})
        }))
    })
}

/// 轮询一次。返回 `{"phase":"awaiting_user|authorized|expired","servers":[…],"pollAfterMs":N}`。
#[no_mangle]
pub extern "C" fn dv_plex_login_poll(session: *const c_char) -> *mut c_char {
    guard("dv_plex_login_poll", || {
        let Some(session) = read_cstr(session) else {
            return plex_reply(Err(crate::sources::plex::error::ApiError::invalid("session")));
        };
        plex_reply(plex_login().poll(&session))
    })
}

/// 放弃一个登录会话（用户关掉登录窗口时调）。幂等。
#[no_mangle]
pub extern "C" fn dv_plex_login_cancel(session: *const c_char) -> *mut c_char {
    guard("dv_plex_login_cancel", || {
        if let Some(session) = read_cstr(session) {
            plex_login().cancel(&session);
        }
        write_json(&Envelope::ok(true))
    })
}

// —— 网盘扫码登录 ——
//
// 115 / 夸克都没有账号密码接口：授权只能在手机 App 里扫码完成。三个函数把
// 二维码矩阵、状态轮询和 Cookie 兑换封在核心；三端只画方块、按间隔轮询。
// 凭据以不透明 JSON 返回，三端写自己的安全存储，不落普通配置、不进日志。

/// 开始一次网盘登录。参数 `{"kind":"p115|quark","app":"...","cookie":"...","proxy":"..."}`。
///
/// `cookie` 非空时直接校验并返回 `state=authorized`，不生成二维码。
#[no_mangle]
pub extern "C" fn dv_cloud_login_start(options: *const c_char) -> *mut c_char {
    guard("dv_cloud_login_start", || {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Start {
            #[serde(default)]
            kind: String,
            #[serde(default)]
            app: String,
            #[serde(default)]
            cookie: String,
            #[serde(default)]
            proxy: String,
        }
        let parsed = read_cstr(options)
            .ok_or_else(|| MediaError::Other("缺少网盘登录参数".into()))
            .and_then(|json| {
                serde_json::from_str::<Start>(&json)
                    .map_err(|_| MediaError::Other("网盘登录参数不是合法 JSON".into()))
            });
        match parsed {
            Ok(start) if start.kind.trim().is_empty() => {
                reply::<serde_json::Value>(Err(MediaError::Other("缺少网盘类型".into())))
            }
            Ok(start) => reply(
                crate::cloud::source::start(
                    &start.kind,
                    &start.app,
                    &start.cookie,
                    &start.proxy,
                )
                .map_err(cloud_error),
            ),
            Err(error) => reply::<serde_json::Value>(Err(error)),
        }
    })
}

/// 轮询一次扫码状态。返回 `state=authorized` 时 `credential` 只出现这一次。
#[no_mangle]
pub extern "C" fn dv_cloud_login_poll(session: *const c_char) -> *mut c_char {
    guard("dv_cloud_login_poll", || {
        let Some(session) = read_cstr(session) else {
            return reply::<serde_json::Value>(Err(MediaError::Other("缺少登录会话".into())));
        };
        reply(crate::cloud::source::poll(&session).map_err(cloud_error))
    })
}

/// 取消并清理登录会话（关掉登录界面时调）。幂等。
#[no_mangle]
pub extern "C" fn dv_cloud_login_cancel(session: *const c_char) -> *mut c_char {
    guard("dv_cloud_login_cancel", || {
        if let Some(session) = read_cstr(session) {
            crate::cloud::source::cancel(&session);
        }
        write_json(&Envelope::ok(true))
    })
}

fn cloud_error(error: crate::cloud::CloudError) -> MediaError {
    MediaError::Other(format!("{}: {}", error.code(), error.message()))
}

/// IPTV 单一入口：`op` 是操作名，`payload` 是 JSON。
///
/// 为什么不像其它接口那样一操作一个函数：直播有 13 个操作（订阅 CRUD、刷新、
/// 频道、EPG、测速、播放计划），每个都加一套 C ABI + JNI + 三端绑定会重复四遍。
/// 这里保持**同一份 `crate::iptv::call` 分发**，三端只包一层薄字符串调用，
/// 字段与行为自然一致。返回仍是统一的 `{ok,data,error}`。
#[no_mangle]
pub extern "C" fn dv_iptv_call(op: *const c_char, payload: *const c_char) -> *mut c_char {
    guard("dv_iptv_call", || {
        let Some(op) = read_cstr(op) else {
            return reply::<()>(Err(MediaError::Other("null op".into())));
        };
        let payload = read_cstr(payload).unwrap_or_else(|| "{}".to_owned());
        reply(crate::iptv::call(&op, &payload).map_err(MediaError::Other))
    })
}

// 让编译器检查反序列化辅助没被误删（各端 DTO 不需要，保留占位）。
#[allow(dead_code)]
fn _assert_deserialize<T: DeserializeOwned>() {}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc;
    use std::time::Duration;

    /// 闸门真的限流：第 3 路要等前两路放掉才进得去。
    #[test]
    fn gate_limits_concurrent_entries() {
        let gate = Gate::new(2);
        let (tx, rx) = mpsc::channel();
        let mut blocked = false;

        std::thread::scope(|scope| {
            let first = gate.enter();
            let second = gate.enter();

            let sender = tx.clone();
            let gate_ref = &gate;
            scope.spawn(move || {
                let _third = gate_ref.enter();
                let _ = sender.send(());
            });

            // 前两路还占着，第三路应该被挡住。
            blocked = rx.recv_timeout(Duration::from_millis(100)).is_err();

            drop(first);
            let entered = rx.recv_timeout(Duration::from_secs(2)).is_ok();
            drop(second);
            assert!(entered, "放掉一路之后，等待的那一路应该进来");
        });

        assert!(blocked, "超过上限的请求不该直接放进去");
    }

    /// Plex 登录 FFI 往返：这三条接口的错误码是字符串、外壳单独（见 plex_reply），
    /// 验证三端解码依赖的结构真的能从 C ABI 出来。全部不碰真实网络：
    /// start 只走参数校验分支（空设备名在发请求前就被拒），poll / cancel 无网络。
    #[test]
    fn plex_login_ffi_round_trip() {
        let read = |text: *mut c_char| -> serde_json::Value {
            assert!(!text.is_null(), "FFI 必须返回 JSON 而不是空指针");
            let parsed = unsafe { CStr::from_ptr(text) }.to_str().expect("UTF-8").to_owned();
            dv_string_free(text);
            serde_json::from_str(&parsed).expect("返回值必须是合法 JSON")
        };

        // 空设备名：核心在发起任何请求之前就拒绝。
        let empty = CString::new("").unwrap();
        let value = read(dv_plex_login_start(empty.as_ptr()));
        assert_eq!(value["ok"], false);
        assert_eq!(value["code"], "INVALID_ARGUMENT");
        assert_eq!(value["retryable"], false);

        // 轮询不存在的会话：具名错误码 SESSION_UNKNOWN（三端按它结束登录）。
        let missing = CString::new("plex-missing").unwrap();
        let value = read(dv_plex_login_poll(missing.as_ptr()));
        assert_eq!(value["ok"], false);
        assert_eq!(value["code"], "SESSION_UNKNOWN");

        // cancel 幂等：不存在的会话、连调两次，都是 ok。
        for _ in 0..2 {
            let value = read(dv_plex_login_cancel(missing.as_ptr()));
            assert_eq!(value["ok"], true);
            assert_eq!(value["data"], true);
        }

        // 空指针参数走统一外壳，不崩溃。
        let value = read(dv_plex_login_poll(ptr::null()));
        assert_eq!(value["ok"], false);
        let value = read(dv_plex_login_cancel(ptr::null()));
        assert_eq!(value["ok"], true);
    }

    /// 网盘登录 FFI 的错误路径：未知类型与不存在的会话都不碰网络。
    #[test]
    fn cloud_login_ffi_rejects_unknown_kind_and_missing_session() {
        let read = |text: *mut c_char| -> serde_json::Value {
            assert!(!text.is_null(), "FFI 必须返回 JSON");
            let parsed = unsafe { CStr::from_ptr(text) }.to_str().expect("UTF-8").to_owned();
            dv_string_free(text);
            serde_json::from_str(&parsed).expect("返回值必须是合法 JSON")
        };

        let unknown = CString::new(r#"{"kind":"dropbox"}"#).unwrap();
        let value = read(dv_cloud_login_start(unknown.as_ptr()));
        assert_eq!(value["ok"], false);
        assert!(value["error"].as_str().unwrap_or_default().contains("INVALID_ARGUMENT"));

        let missing = CString::new("cloud-missing").unwrap();
        let value = read(dv_cloud_login_poll(missing.as_ptr()));
        assert_eq!(value["ok"], false);
        assert!(value["error"].as_str().unwrap_or_default().contains("AUTH_EXPIRED"));

        for _ in 0..2 {
            let value = read(dv_cloud_login_cancel(missing.as_ptr()));
            assert_eq!(value["ok"], true);
        }
        let value = read(dv_cloud_login_cancel(ptr::null()));
        assert_eq!(value["ok"], true);
    }

    #[test]
    fn reply_preserves_structured_error_retryable() {
        let read = |text: *mut c_char| -> serde_json::Value {
            assert!(!text.is_null(), "FFI 必须返回 JSON 而不是空指针");
            let parsed = unsafe { CStr::from_ptr(text) }.to_str().expect("UTF-8").to_owned();
            dv_string_free(text);
            serde_json::from_str(&parsed).expect("返回值必须是合法 JSON")
        };
        let custom = read(reply::<serde_json::Value>(Err(MediaError::Custom {
            code: "RATE_LIMITED".into(),
            message: "请稍后重试".into(),
            retryable: true,
        })));
        assert_eq!(custom["errorCode"], "RATE_LIMITED");
        assert_eq!(custom["retryable"], true);

        let provider = read(reply::<serde_json::Value>(Err(MediaError::Provider {
            code: "NOT_ALLOWED",
            message: "无权访问",
            retryable: false,
        })));
        assert_eq!(provider["errorCode"], "NOT_ALLOWED");
        assert_eq!(provider["retryable"], false);
    }

    #[test]
    fn scoped_query_rejects_nonempty_invalid_json() {
        let malformed = CString::new("{").unwrap();
        let error = read_query_strict(malformed.as_ptr()).unwrap_err();
        assert!(matches!(&error, MediaError::Custom { code, .. } if code == "INVALID_REQUEST"));
        assert!(read_query(malformed.as_ptr()).filters.is_empty());

        let empty = CString::new("").unwrap();
        assert!(read_query_strict(empty.as_ptr()).is_ok());
        assert!(read_query_strict(ptr::null()).is_ok());
        let valid = CString::new(r#"{"filters":{"genre":"drama"}}"#).unwrap();
        let parsed = read_query_strict(valid.as_ptr()).unwrap();
        assert_eq!(parsed.filters.get("genre").and_then(|value| value.as_str()), Some("drama"));

        let hub = dv_hub_new();
        assert!(!hub.is_null());
        let source = CString::new("missing").unwrap();
        let scope = CString::new("").unwrap();
        let read = |text: *mut c_char| -> serde_json::Value {
            assert!(!text.is_null(), "FFI 必须返回 JSON 而不是空指针");
            let parsed = unsafe { CStr::from_ptr(text) }.to_str().expect("UTF-8").to_owned();
            dv_string_free(text);
            serde_json::from_str(&parsed).expect("返回值必须是合法 JSON")
        };
        let value = read(dv_hub_custom_filters_scoped(
            hub,
            source.as_ptr(),
            scope.as_ptr(),
            malformed.as_ptr(),
        ));
        assert_eq!(value["ok"], false);
        assert_eq!(value["errorCode"], "INVALID_REQUEST");
        dv_hub_free(hub);
    }

    /// reply() 出口不变量：服务器文本在出口统一清洗、code 原样保留。
    /// 直接构造脏错误走出口，钉住不变量——reply() 任一分支的 sanitize 接线被回退，
    /// 本用例即红（控制字符残留 / 超长不截都会咬住）。
    #[test]
    fn reply_sanitizes_error_text_at_the_exit() {
        let read = |text: *mut c_char| -> serde_json::Value {
            assert!(!text.is_null(), "FFI 必须返回 JSON 而不是空指针");
            let parsed = unsafe { CStr::from_ptr(text) }.to_str().expect("UTF-8").to_owned();
            dv_string_free(text);
            serde_json::from_str(&parsed).expect("返回值必须是合法 JSON")
        };
        let has_control = |s: &str| {
            s.chars().any(|c| matches!(c, '\u{0}'..='\u{1F}' | '\u{7F}'..='\u{9F}'))
        };

        // Api 分支：服务器 msg 带控制字符（BEL / 换行）且超长。
        let dirty = format!("token\u{7} expired\n{}", "字".repeat(300));
        let value = read(reply::<serde_json::Value>(Err(MediaError::Api {
            code: 401,
            msg: dirty,
        })));
        assert_eq!(value["ok"], false);
        let error = value["error"].as_str().expect("error 必须是字符串");
        assert!(!has_control(error), "出口文本不得含控制字符：{error:?}");
        assert!(
            error.chars().count() <= 201,
            "出口文本至多 200 字符加省略号：{}",
            error.chars().count()
        );
        assert!(error.ends_with('…'), "截断必须带省略号：{error:?}");
        assert_eq!(
            value["code"].as_i64(),
            Some(401),
            "code 是外壳的判断依据，必须原样保留"
        );

        // 通用分支（非 Api）：网络错误文本同样要清洗（ANSI 转义注入）。
        let value = read(reply::<serde_json::Value>(Err(MediaError::Other(
            "http error\u{1B}]0;31m red\n".into(),
        ))));
        let error = value["error"].as_str().expect("error 必须是字符串");
        assert!(!has_control(error), "出口文本不得含控制字符：{error:?}");
        assert!(error.contains("http error"), "控制字符之外的文本要保留：{error:?}");
    }
}


// —— 手动刮削 / 选择性同步 ——

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct ScrapeRunPayload {
    data_dir: String,
    source_id: String,
    items: Vec<crate::scrape::ScrapeInput>,
    online: bool,
    tmdb_api_key: String,
    language: String,
    proxy: String,
}

/// 手动刮削：只处理调用方递进来的已缓存条目，不列目录、不访问网盘。
///
/// 入参：`{dataDir, sourceId?, items:[{sourceId?,itemId,name,localPath?,thumbUrl?,kind?}],
/// online?, tmdbApiKey?, language?, proxy?}`。
#[no_mangle]
pub extern "C" fn dv_scrape_run(payload: *const c_char) -> *mut c_char {
    guard("dv_scrape_run", || {
        let Some(text) = read_cstr(payload) else {
            return reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(
                "缺少参数".into(),
            )));
        };
        let parsed: ScrapeRunPayload = match serde_json::from_str(&text) {
            Ok(parsed) => parsed,
            Err(_) => {
                return reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(
                    "参数不是合法 JSON".into(),
                )))
            }
        };
        if parsed.data_dir.trim().is_empty() {
            return reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(
                "缺少 dataDir".into(),
            )));
        }
        let mut items = parsed.items;
        for item in &mut items {
            if item.source_id.trim().is_empty() {
                item.source_id = parsed.source_id.clone();
            }
        }
        let report = crate::scrape::run(
            std::path::Path::new(parsed.data_dir.trim()),
            &items,
            &crate::scrape::ScrapeOptions {
                online: parsed.online,
                tmdb_api_key: parsed.tmdb_api_key,
                language: parsed.language,
                proxy: parsed.proxy,
            },
        );
        reply(Ok(report))
    })
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct ScrapeSyncPayload {
    op: String,
    data_dir: String,
    section: Option<serde_json::Value>,
}

/// 刮削缓存的同步辅助：`stats` / `export` / `apply`。
#[no_mangle]
pub extern "C" fn dv_scrape_sync(payload: *const c_char) -> *mut c_char {
    guard("dv_scrape_sync", || {
        let Some(text) = read_cstr(payload) else {
            return reply::<serde_json::Value>(Err(MediaError::Other("缺少参数".into())));
        };
        let parsed: ScrapeSyncPayload = match serde_json::from_str(&text) {
            Ok(parsed) => parsed,
            Err(_) => {
                return reply::<serde_json::Value>(Err(MediaError::Other(
                    "参数不是合法 JSON".into(),
                )))
            }
        };
        let dir = std::path::Path::new(parsed.data_dir.trim());
        if parsed.data_dir.trim().is_empty() {
            return reply::<serde_json::Value>(Err(MediaError::Other("缺少 dataDir".into())));
        }
        match parsed.op.as_str() {
            "stats" => reply(Ok(serde_json::to_value(crate::scrape::cache_stats(dir))
                .unwrap_or(serde_json::Value::Null))),
            "export" => reply(Ok(crate::scrape::export_sync_section(dir))),
            "apply" => {
                let Some(section) = parsed.section else {
                    return reply::<serde_json::Value>(Err(MediaError::Other(
                        "缺少 section".into(),
                    )));
                };
                let (applied, skipped) = crate::scrape::apply_sync_section(dir, &section);
                reply(Ok(serde_json::json!({
                    "applied": applied,
                    "skipped": skipped,
                })))
            }
            _ => reply::<serde_json::Value>(Err(MediaError::Other(
                "不支持的刮削同步操作".into(),
            ))),
        }
    })
}

/// WebDAV 配置同步的统一入口。`op` 见 `sync::call`（configure/status/test/sync/...）。
/// 返回值已经是 `{ok,...}` 信封，不再包一层。
#[no_mangle]
pub extern "C" fn dv_sync_call(op: *const c_char, payload: *const c_char) -> *mut c_char {
    let text = catch_unwind(AssertUnwindSafe(|| {
        let op = read_cstr(op).unwrap_or_default();
        let payload = read_cstr(payload).unwrap_or_default();
        crate::sync::call(&op, &payload)
    }))
    .unwrap_or_else(|_| r#"{"ok":false,"code":"INTERNAL","error":"rust panic"}"#.to_owned());
    CString::new(text)
        .map(|text| text.into_raw())
        .unwrap_or(ptr::null_mut())
}


#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct ProgressSyncPayload {
    op: String,
    data_dir: String,
    section: Option<serde_json::Value>,
}

/// 观看进度文件的同步辅助：`export` / `apply`。
#[no_mangle]
pub extern "C" fn dv_progress_sync(payload: *const c_char) -> *mut c_char {
    guard("dv_progress_sync", || {
        let Some(text) = read_cstr(payload) else {
            return reply::<serde_json::Value>(Err(MediaError::Other("缺少参数".into())));
        };
        let parsed: ProgressSyncPayload = match serde_json::from_str(&text) {
            Ok(parsed) => parsed,
            Err(_) => {
                return reply::<serde_json::Value>(Err(MediaError::Other(
                    "参数不是合法 JSON".into(),
                )))
            }
        };
        let dir = std::path::Path::new(parsed.data_dir.trim());
        if parsed.data_dir.trim().is_empty() {
            return reply::<serde_json::Value>(Err(MediaError::Other("缺少 dataDir".into())));
        }
        match parsed.op.as_str() {
            "export" => reply(Ok(crate::sync::progress::export(dir))),
            "apply" => {
                let Some(section) = parsed.section else {
                    return reply::<serde_json::Value>(Err(MediaError::Other(
                        "缺少 section".into(),
                    )));
                };
                let (applied, skipped) = crate::sync::progress::apply(dir, &section);
                reply(Ok(serde_json::json!({
                    "applied": applied,
                    "skipped": skipped,
                })))
            }
            _ => reply::<serde_json::Value>(Err(MediaError::Other(
                "不支持的进度同步操作".into(),
            ))),
        }
    })
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct ScrapeSourcePayload {
    config: Option<SourceConfig>,
    online: bool,
    tmdb_api_key: String,
    language: String,
    proxy: String,
    /// 分批刮削：本批起点；缺省 0。
    offset: Option<usize>,
    /// 本批上限（核心再夹到 MAX_ITEMS）；缺省一次跑完。
    limit: Option<usize>,
}

/// 直接刮一个本地 / STRM 源（登录扫描后读同目录 NFO/海报）。
#[no_mangle]
pub extern "C" fn dv_scrape_source(payload: *const c_char) -> *mut c_char {
    guard("dv_scrape_source", || {
        let Some(text) = read_cstr(payload) else {
            return reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(
                "缺少参数".into(),
            )));
        };
        let parsed: ScrapeSourcePayload = match serde_json::from_str(&text) {
            Ok(parsed) => parsed,
            Err(_) => {
                return reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(
                    "参数不是合法 JSON".into(),
                )))
            }
        };
        let Some(config) = parsed.config else {
            return reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(
                "缺少 config".into(),
            )));
        };
        match crate::scrape::run_source(
            &config,
            parsed.online,
            &parsed.tmdb_api_key,
            &parsed.language,
            &parsed.proxy,
            parsed.offset,
            parsed.limit,
        ) {
            Ok(report) => reply(Ok(report)),
            Err(error) => reply::<crate::scrape::ScrapeReport>(Err(MediaError::Other(error))),
        }
    })
}
