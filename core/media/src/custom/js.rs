//! QuickJS 受限运行时与 DVPlayer 宿主桥接。
//!
//! 设计约束：
//! - 每个源实例一个独立上下文（独立全局、独立 store、独立缓存）；
//! - 活跃实例数有配额；单次调用受总超时、JS 堆 64 MiB、栈上限与取消控制；
//! - 宿主能力只通过 `__dv_native(name, payloadJson)` 进入 Rust，脚本拿不到
//!   文件系统、系统命令、宿主密钥或其它实例；
//! - JS 引擎不是系统沙箱：超时后中断执行，异常后继续使用（必要时重建上下文）。

mod cache;

use std::cell::RefCell;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use rquickjs::{Context, Function, Promise, Runtime};
use serde_json::{json, Value};

use crate::custom::crypto;
use crate::custom::net::{self, HttpRequestSpec, NetworkPolicy, RequestContext};
use crate::custom::store::{self, InstanceState, MAX_STORE_BYTES};
use crate::error::{MediaError, Result};

mod batch;

/// 单个源脚本的堆上限。
///
/// 大体积脚本把整站索引拆页缓存进 store，detail 命中大条目时 32 MiB
/// 不够（实测 20 部里 5 部直接 OOM）。这是 QuickJS 的堆上限，不是预分配：
/// 只有真正用到才占内存。
pub const JS_MEMORY_LIMIT: usize = 64 * 1024 * 1024;
pub const JS_STACK_LIMIT: usize = 512 * 1024;
pub const MAX_SCRIPT_BYTES: usize = 5 * 1024 * 1024;
pub const REGISTER_TIMEOUT: Duration = Duration::from_secs(5);
pub const NORMAL_TIMEOUT: Duration = Duration::from_secs(15);
pub const PLAY_TIMEOUT: Duration = Duration::from_secs(30);
pub const PROBE_TIMEOUT: Duration = Duration::from_secs(35);
/// 全进程同时存在的 JS 运行时对象上限（按 `Worker` 计数，不等已取消线程退出）。
pub const MAX_RUNTIME_WORKERS: usize = 8;
/// 槽位满时先等一小段时间：重连/替换源时旧 `Worker` 可能正在被取消，
/// 立即报错会把「旧实例还没退、新实例已经起」误判成真的超过上限。
const RUNTIME_SLOT_WAIT: Duration = Duration::from_secs(2);
static ACTIVE_WORKERS: AtomicUsize = AtomicUsize::new(0);

struct WorkerSlot;
impl WorkerSlot {
    fn acquire() -> Result<Self> {
        let deadline = Instant::now() + RUNTIME_SLOT_WAIT;
        loop {
            let current = ACTIVE_WORKERS.load(Ordering::Acquire);
            if current < MAX_RUNTIME_WORKERS
                && ACTIVE_WORKERS
                    .compare_exchange(current, current + 1, Ordering::AcqRel, Ordering::Acquire)
                    .is_ok()
            {
                return Ok(Self);
            }
            if Instant::now() >= deadline {
                return Err(MediaError::Custom {
                    code: "RUNTIME_LIMIT".into(),
                    message: "活跃的自定义源运行时过多，请关闭其它源后重试".into(),
                    retryable: true,
                });
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}
impl Drop for WorkerSlot {
    fn drop(&mut self) {
        ACTIVE_WORKERS.fetch_sub(1, Ordering::AcqRel);
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ScriptKind {
    DvPlayer,
}

impl ScriptKind {
    fn as_str(self) -> &'static str {
        "dvplayer"
    }
}

#[derive(Clone, Debug)]
pub struct RegisteredScript {
    pub kind: ScriptKind,
    /// 定义的结构化摘要；函数字段用 `{"__fn":true}` 标记。
    pub definition: Value,
}

const HOST_PRELUDE: &str = r#"
(function () {
  'use strict';
  if (globalThis.__dvHostInstalled) return;
  globalThis.__dvHostInstalled = true;

  function native(name, payload) {
    if (typeof globalThis.__dv_native !== 'function') {
      const err = new Error('宿主桥接不可用');
      err.code = 'HOST_UNAVAILABLE';
      throw err;
    }
    const text = globalThis.__dv_native(String(name), JSON.stringify(payload === undefined ? null : payload));
    let value;
    try { value = JSON.parse(String(text)); }
    catch (_) { const err = new Error('宿主返回格式异常'); err.code = 'HOST_ERROR'; throw err; }
    if (value && value.__error) {
      const info = value.__error;
      const err = new Error(String(info.message || info.code || '失败'));
      err.code = String(info.code || 'ERROR');
      if (info.details !== undefined) err.details = info.details;
      throw err;
    }
    return value === undefined ? null : value;
  }
  function cancelledError() {
    const err = new Error('已取消');
    err.code = 'CANCELLED';
    return err;
  }
  function browserUnavailable() {
    const err = new Error('当前宿主没有可用的隔离浏览器会话');
    err.code = 'UNSUPPORTED';
    return err;
  }
  function makeAsync(fn) {
    return function () {
      try { return Promise.resolve(fn.apply(null, arguments)); }
      catch (e) { return Promise.reject(e); }
    };
  }
  globalThis.__dv_native_async = makeAsync(native);
  globalThis.__dv_html_load = function (html) { return globalThis.__dvHtml.load(String(html)); };
  globalThis.__dv_url = {
    resolve: function (value, base) {
      return native('url.resolve', { value: String(value), base: base === undefined || base === null ? null : String(base) }).value;
    },
    origin: function (value) {
      return native('url.origin', { value: String(value) }).origin;
    }
  };

  let dvplayer = {
    version: 1,
    registerSource: function (def) {
      if (globalThis.__dv_dvp_def) throw new Error('只允许注册一个 DVPlayer 源定义');
      globalThis.__dv_def_count = (globalThis.__dv_def_count || 0) + 1;
      if (globalThis.__dv_def_count > 1) throw new Error('只允许注册一个源定义');
      if (!def || typeof def !== 'object') throw new Error('registerSource 需要对象定义');
      globalThis.__dv_dvp_def = def;
    },
    log: function (level, message) {
      try { native('log', { level: String(level).slice(0, 16), message: String(message).slice(0, 512) }); } catch (_) {}
    },
    http: {
      request: function (req) { return globalThis.__dv_native_async('http.request', req || {}); }
    },
    crypto: {
      random: function (n) { return native('crypto', { op: 'random', n: Number(n) || 0 }).data; },
      hash: function (algo, input) { return native('crypto', { op: 'hash', algo: String(algo), input: String(input) }).data; },
      gzip: function (input) { return native('crypto', { op: 'gzip', input: String(input) }).data; },
      gunzip: function (input) { return native('crypto', { op: 'gunzip', input: String(input) }).data; },
      aes: function (cfg) {
        const c = cfg || {};
        const result = native('crypto', {
          op: 'aes', decrypt: !!c.decrypt, cipher: String(c.cipher || ''), key: String(c.key || ''),
          iv: c.iv === undefined ? '' : String(c.iv), data: String(c.data || ''),
          padding: c.padding === undefined ? 'pkcs7' : String(c.padding)
        });
        return { data: result.data };
      }
    },
    store: {
      get: function (key) { return globalThis.__dv_native_async('store.get', { key: String(key) }).then(function (r) { return r.found ? r.value : undefined; }); },
      set: function (key, value) { return globalThis.__dv_native_async('store.set', { key: String(key), value: String(value) }).then(function () { return undefined; }); },
      remove: function (key) { return globalThis.__dv_native_async('store.remove', { key: String(key) }).then(function () { return undefined; }); }
    }
  };
  // 也挂到 globalThis.host，兼容参考宿主写法。
  globalThis.dvplayer = dvplayer;
  globalThis.host = dvplayer;

  globalThis.__dv_make_env = function (settingsJson, capsJson, enforceJson) {
    const settings = JSON.parse(String(settingsJson || '{}'));
    const capabilities = JSON.parse(String(capsJson || '{}'));
    const enforceCaps = enforceJson === true || enforceJson === 'true';
    const signal = {
      get aborted() {
        try { return !!native('signal.aborted', {}).aborted; } catch (_) { return false; }
      },
      throwIfAborted: function () {
        if (this.aborted) throw cancelledError();
      }
    };
    return {
      settings: settings,
      store: dvplayer.store,
      cache: {
        get: async key => (await globalThis.__dv_native_async('cache.get', { key })).value ?? undefined,
        set: (key, value, ttlMs) => globalThis.__dv_native_async('cache.set', { key, value, ttlMs }).then(() => undefined),
        remove: key => globalThis.__dv_native_async('cache.remove', { key }).then(() => undefined),
        clear: (key = '') => globalThis.__dv_native_async('cache.clear', { key }),
        stats: (key = '') => globalThis.__dv_native_async('cache.stats', { key })
      },
      capabilities: capabilities,
      signal: signal,
      url: globalThis.__dv_url,
      fail: function (code, message, details) {
        const err = new Error(String(message || code || '失败'));
        err.code = String(code || 'ERROR');
        if (details !== undefined) err.details = details;
        throw err;
      },
      browser: {
        run: function () { throw browserUnavailable(); }
      },
      http: {
        get: function (target, options) {
          const opts = options || {};
          const request = { url: String(target), method: 'GET', query: opts.query, headers: opts.headers,
            responseType: opts.responseType || 'text', timeoutMs: opts.timeoutMs,
            maxResponseBytes: opts.maxResponseBytes };
          return globalThis.__dv_native_async('http.get', request);
        },
        request: function (req) { return dvplayer.http.request(req || {}); },
        batch: function (requests, options) {
          return globalThis.__dv_native_async('http.batch', { requests: requests, options: options });
        }
      },
      html: {
        load: function (html) {
          if (enforceCaps && capabilities.html !== true) {
            const err = new Error('源未声明 html 能力');
            err.code = 'NOT_ALLOWED';
            throw err;
          }
          return globalThis.__dv_html_load(html);
        }
      }
    };
  };

  globalThis.__dv_serialize_def = function (_kind) {
    const def = globalThis.__dv_dvp_def;
    if (!def) return null;
    return JSON.stringify(def, function (_key, value) {
      if (typeof value === 'function') return { __fn: true };
      if (typeof value === 'undefined') return null;
      return value;
    });
  };

  globalThis.__dv_invoke = async function (kind, method, reqJson, settingsJson, capsJson, enforceJson) {
    try {
      const req = JSON.parse(String(reqJson || '{}'));
      const def = globalThis.__dv_dvp_def;
      if (!def) throw new Error('源定义尚未注册');
      const env = globalThis.__dv_make_env(settingsJson, capsJson || '{}', enforceJson);
      let result;
      if (method === 'libraries') result = def.libraries ? await def.libraries(env, req) : [];
      else if (method === 'home') {
        if (typeof def.home !== 'function') throw new Error('源没有 home');
        result = await def.home(env, req);
      }
      else if (method === 'filters') {
        if (typeof def.filters !== 'function') throw new Error('源没有 filters');
        result = await def.filters(env, req);
      }
      else if (method === 'image') {
        if (typeof def.image !== 'function') throw new Error('源没有 image');
        result = await def.image(env, req);
      }
      else if (method === 'list') result = await def.list(env, req);
      else if (method === 'search') result = def.search ? await def.search(env, req) : { items: [] };
      else if (method === 'detail') result = await def.detail(env, req);
      else if (method === 'children') result = def.children ? await def.children(env, req) : { items: [] };
      else if (method === 'play') result = await def.play(env, req);
      else if (method === 'programmes') result = def.programmes ? await def.programmes(env, req) : null;
      else if (method === 'resolveMeta') result = def.resolveMeta ? await def.resolveMeta(env, req) : null;
      else if (method === 'media.playlist') {
        if (!def.media || !def.media.playlist) throw new Error('源没有 media.playlist');
        result = await def.media.playlist(env, req);
      } else if (method === 'media.request') {
        if (!def.media || !def.media.request) throw new Error('源没有 media.request');
        result = await def.media.request(env, req);
      } else throw new Error('未知的 DVPlayer 方法');
      return JSON.stringify({ ok: true, data: result === undefined ? null : result });
    } catch (e) {
      let message = '脚本执行失败';
      try { message = String(e && e.message ? e.message : e); } catch (_) {}
      let code = 'SCRIPT_ERROR';
      try { if (e && e.code) code = String(e.code); } catch (_) {}
      let details = null;
      try { if (e && e.details !== undefined) details = e.details; } catch (_) {}
      return JSON.stringify({ ok: false, error: { code: code.slice(0, 64), message: message.slice(0, 1024), details: details } });
    }
  };
})();
"#;

struct HostState {
    cache: cache::Cache,
    active: bool,
    kind: ScriptKind,
    policy: NetworkPolicy,
    cancel: net::CancelToken,
    deadline: Instant,
    state: Arc<Mutex<InstanceState>>,
    caps: Value,
    enforce_caps: bool,
}

type SharedHost = Rc<RefCell<HostState>>;

#[derive(Clone)]
struct InterruptState {
    cancel: net::CancelToken,
    deadline_ms: Arc<AtomicU64>,
}

impl InterruptState {
    fn expired(&self) -> bool {
        if self.cancel.is_cancelled() {
            return true;
        }
        let deadline = self.deadline_ms.load(Ordering::Relaxed);
        deadline != 0 && now_ms() >= deadline
    }
}

fn now_ms() -> u64 {
    store::now_ms()
}

fn install_native(ctx: &rquickjs::Ctx<'_>, shared: SharedHost) -> std::result::Result<(), rquickjs::Error> {
    let func = Function::new(ctx.clone(), move |name: String, payload: String| -> String {
        let result = if name == "http.batch" && payload.len() > batch::MAX_PAYLOAD_BYTES {
            Err(native_error("INVALID_ARGUMENT", "批量请求超过 1 MiB 上限"))
        } else {
            let value: Value = serde_json::from_str(&payload).unwrap_or(Value::Null);
            handle_native(&shared, &name, value)
        };
        match result {
            Ok(value) => serde_json::to_string(&value).unwrap_or_else(|_| "null".into()),
            Err(err) => {
                let (code, message, retryable) = match &err {
                    MediaError::Custom { code, message, retryable } => (code.clone(), message.clone(), *retryable),
                    other => ("ERROR".into(), other.to_string(), false),
                };
                serde_json::to_string(&json!({
                    "__error": { "code": code, "message": message, "retryable": retryable }
                }))
                .unwrap_or_else(|_| "{\"__error\":{\"code\":\"ERROR\",\"message\":\"失败\"}}".into())
            }
        }
    })?;
    ctx.globals().set("__dv_native", func)?;
    Ok(())
}

fn handle_native(shared: &SharedHost, name: &str, payload: Value) -> Result<Value> {
    let (active, kind, policy, cancel, deadline, state, caps, enforce_caps) = {
        let host = shared.borrow();
        (
            host.active,
            host.kind,
            host.policy.clone(),
            host.cancel.clone(),
            host.deadline,
            host.state.clone(),
            host.caps.clone(),
            host.enforce_caps,
        )
    };
    if !active && !matches!(name, "url.resolve" | "url.origin" | "crypto") {
        return Err(MediaError::Custom {
            code: "STAGE_FORBIDDEN".into(),
            message: "源注册阶段不允许调用宿主能力".into(),
            retryable: false,
        });
    }
    match name {
        "url.resolve" => {
            let value = payload.get("value").and_then(Value::as_str).unwrap_or("");
            let base = payload.get("base").and_then(Value::as_str);
            let resolved = net::resolve_url(value, base)?;
            Ok(json!({ "value": resolved }))
        }
        "url.origin" => {
            let value = payload.get("value").and_then(Value::as_str).unwrap_or("");
            let origin = net::origin_of(value)?;
            Ok(json!({ "origin": origin }))
        }
        "signal.aborted" => Ok(json!({ "aborted": cancel.is_cancelled() || Instant::now() >= deadline })),
        "log" => {
            // 不把脚本日志写进系统日志：可能带查询串或凭据。
            let _ = payload.get("level");
            let _ = payload.get("message");
            Ok(json!({}))
        }
        "http.get" | "http.request" | "http.batch" => {
            require_capability(enforce_caps, &caps, "http")?;
            let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline };
            if name == "http.batch" {
                return batch::run(&ctx, &payload);
            }
            send_http(&ctx, name, &payload, net::MAX_RESPONSE_BYTES)
        }
        "crypto" => {
            require_capability(enforce_caps, &caps, "crypto")?;
            let op = payload.get("op").and_then(Value::as_str).unwrap_or("");
            match op {
                "random" => {
                    let n = payload.get("n").and_then(Value::as_u64).unwrap_or(0) as usize;
                    Ok(json!({ "data": crypto::random_base64(n)? }))
                }
                "hash" => {
                    let algo = payload.get("algo").and_then(Value::as_str).unwrap_or("");
                    let input = crypto::decode_b64(payload.get("input").and_then(Value::as_str).unwrap_or(""))?;
                    Ok(json!({ "data": crypto::hash_base64(algo, &input)? }))
                }
                "gzip" => {
                    let input = crypto::decode_b64(payload.get("input").and_then(Value::as_str).unwrap_or(""))?;
                    Ok(json!({ "data": crypto::gzip_base64(&input)? }))
                }
                "gunzip" => {
                    let input = crypto::decode_b64(payload.get("input").and_then(Value::as_str).unwrap_or(""))?;
                    Ok(json!({ "data": crypto::gunzip_base64(&input)? }))
                }
                "aes" => {
                    let decrypt = payload.get("decrypt").and_then(Value::as_bool).unwrap_or(false);
                    let cipher = payload.get("cipher").and_then(Value::as_str).unwrap_or("");
                    let key = crypto::decode_b64(payload.get("key").and_then(Value::as_str).unwrap_or(""))?;
                    let iv = crypto::decode_b64(payload.get("iv").and_then(Value::as_str).unwrap_or(""))?;
                    let data = crypto::decode_b64(payload.get("data").and_then(Value::as_str).unwrap_or(""))?;
                    let padding = payload.get("padding").and_then(Value::as_str).unwrap_or("pkcs7");
                    let out = crypto::aes(decrypt, cipher, &key, &iv, &data, padding)?;
                    Ok(json!({ "data": crypto::encode_b64(&out) }))
                }
                _ => Err(native_error("UNSUPPORTED", "不支持的 crypto 操作")),
            }
        }
        "cache.get" | "cache.set" | "cache.remove" | "cache.clear" | "cache.stats" => {
            require_capability(enforce_caps, &caps, "storage")?;
            shared.borrow_mut().cache.call(name, &payload, &cancel, deadline)
        }
        "store.get" | "store.set" | "store.remove" => {
            require_capability(enforce_caps, &caps, "storage")?;
            let key = payload.get("key").and_then(Value::as_str).unwrap_or("");
            if key.is_empty() || key.len() > 1024 {
                return Err(native_error("INVALID_ARGUMENT", "存储键无效"));
            }
            let mut state = state.lock().unwrap_or_else(|p| p.into_inner());
            match name {
                "store.get" => match state.store_get(key) {
                    Some(value) => Ok(json!({ "found": true, "value": value })),
                    None => Ok(json!({ "found": false })),
                },
                "store.set" => {
                    let value = payload.get("value").and_then(Value::as_str).unwrap_or("");
                    if value.len() > MAX_STORE_BYTES {
                        return Err(native_error("STORE_LIMIT", "脚本存储超过 5 MiB 上限"));
                    }
                    state.store_set(key.to_string(), value.to_string())?;
                    Ok(json!({}))
                }
                _ => {
                    state.store_remove(key);
                    Ok(json!({}))
                }
            }
        }
        other => Err(native_error("UNSUPPORTED", &format!("未知宿主能力：{other}"))),
    }
}

fn require_capability(enforce: bool, caps: &Value, name: &str) -> Result<()> {
    if !enforce {
        return Ok(());
    }
    if caps.get(name).and_then(Value::as_bool) == Some(true) {
        return Ok(());
    }
    Err(native_error("NOT_ALLOWED", &format!("源未声明 {name} 能力")))
}

fn native_error(code: &str, message: &str) -> MediaError {
    MediaError::Custom {
        code: code.to_string(),
        message: message.to_string(),
        retryable: false,
    }
}

fn send_http(ctx: &RequestContext<'_>, name: &str, payload: &Value, limit: usize) -> Result<Value> {
    let mut req = build_http_request(name, payload, ctx.deadline)?;
    req.max_bytes = req.max_bytes.min(limit);
    let response = net::send(ctx, &req)?;
    let headers = response.headers.into_iter().map(|(k, v)| (k, Value::String(v))).collect();
    let binary = name == "http.request";
    let data = if binary || payload.get("responseType").and_then(Value::as_str) == Some("base64") {
        crypto::encode_b64(&response.body)
    } else {
        let mut body = response.body;
        if body.starts_with(&[0xEF, 0xBB, 0xBF]) {
            body.drain(..3);
        }
        String::from_utf8(body).map_err(|_| native_error("INVALID_RESPONSE", "响应不是有效的 UTF-8 文本"))?
    };
    Ok(Value::Object(serde_json::Map::from_iter([
        ("status".into(), Value::from(response.status)),
        ("url".into(), Value::String(response.url)),
        ("headers".into(), Value::Object(headers)),
        (if binary { "body" } else { "data" }.into(), Value::String(data)),
    ])))
}

fn build_http_request(name: &str, payload: &Value, deadline: Instant) -> Result<HttpRequestSpec> {
    let raw_url = payload.get("url").and_then(Value::as_str).unwrap_or("").trim();
    if raw_url.is_empty() {
        return Err(native_error("INVALID_URL", "URL 为空"));
    }
    let mut url = if matches!(payload.get("url").and_then(Value::as_str), Some(u) if u.starts_with('/')) {
        return Err(native_error("INVALID_URL", "URL 必须是绝对地址"));
    } else {
        Url::parse(raw_url).map_err(|_| native_error("INVALID_URL", "URL 格式无效"))?
    };
    if let Some(query) = payload.get("query") {
        if let Value::Object(map) = query {
            {
                let mut pairs = url.query_pairs_mut();
                let mut repeated_key_budget = batch::MAX_PAYLOAD_BYTES;
                for (key, value) in map {
                    match value {
                        Value::Null => continue,
                        Value::String(s) => {
                            pairs.append_pair(key, s);
                        }
                        Value::Number(n) => {
                            pairs.append_pair(key, &n.to_string());
                        }
                        Value::Bool(b) => {
                            pairs.append_pair(key, if *b { "true" } else { "false" });
                        }
                        Value::Array(list) => {
                            for item in list {
                                if let Some(s) = item.as_str() {
                                    // 数组会为每个值重写键名，避免短 JSON 展开成超大 URL。
                                    if name == "http.batch" {
                                        repeated_key_budget = repeated_key_budget.checked_sub(key.len()).ok_or_else(|| {
                                            native_error("INVALID_ARGUMENT", "批量请求展开后的查询参数过长")
                                        })?;
                                    }
                                    pairs.append_pair(key, s);
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
        }
    }
    let method = if name == "http.get" {
        "GET".to_string()
    } else {
        payload
            .get("method")
            .and_then(Value::as_str)
            .unwrap_or("GET")
            .to_ascii_uppercase()
    };
    let mut headers = Vec::new();
    if let Some(Value::Object(map)) = payload.get("headers") {
        for (key, value) in map {
            if headers.len() >= net::MAX_REQUEST_HEADERS {
                return Err(native_error("INVALID_ARGUMENT", "请求头数量过多"));
            }
            let value = match value {
                Value::String(s) => s.clone(),
                Value::Number(n) => n.to_string(),
                Value::Bool(b) => b.to_string(),
                _ => continue,
            };
            headers.push((key.clone(), value));
        }
    }
    let body = if let Some(text) = payload.get("bodyBase64").and_then(Value::as_str) {
        if text.is_empty() {
            None
        } else {
            Some(crypto::decode_b64(text)?)
        }
    } else {
        None
    };
    let remaining_ms = deadline.saturating_duration_since(Instant::now()).as_millis() as u64;
    let requested = payload.get("timeoutMs").and_then(Value::as_u64).unwrap_or(15_000).clamp(1, 15_000);
    let timeout_ms = requested.min(remaining_ms.max(1));
    let max_key = if name == "http.request" { "maxBytes" } else { "maxResponseBytes" };
    let max_bytes = payload
        .get(max_key)
        .or_else(|| payload.get("maxBytes"))
        .and_then(Value::as_u64)
        .map(|n| n as usize)
        .unwrap_or(net::MAX_RESPONSE_BYTES)
        .clamp(1, net::MAX_RESPONSE_BYTES);
    Ok(HttpRequestSpec {
        method,
        url: url.to_string(),
        headers,
        body,
        timeout: Duration::from_millis(timeout_ms),
        max_bytes,
    })
}

use url::Url;

struct Worker {
    tx: Option<mpsc::Sender<Job>>,
    interrupt: InterruptState,
    handle: Option<std::thread::JoinHandle<()>>,
    /// 槽位跟随 `Worker` 所有权：源被替换 / 超时重建时，旧运行时一经取消就
    /// 立刻归还配额，不再等已取消的后台线程真正退出。否则「旧线程还没退、
    /// 新线程已经起」会让活跃数虚高（4 个源切前后台重连时会瞬间占满 8 个槽位，
    /// 再建一个就报 RUNTIME_LIMIT）。
    _slot: WorkerSlot,
}

struct Job {
    method: String,
    req: Value,
    settings: Value,
    caps: Value,
    enforce_caps: bool,
    policy: NetworkPolicy,
    cancel: net::CancelToken,
    deadline: Instant,
    reply: mpsc::Sender<Result<Value>>,
}

impl Worker {
    fn spawn(kind: ScriptKind, source: Arc<Vec<u8>>, state: Arc<Mutex<InstanceState>>, cache_path: Option<std::path::PathBuf>, initial_timeout: Duration) -> Result<Self> {
        // 槽位先由 spawn 本地持有，成功后交给 Worker；任何失败路径都在返回前释放。
        let slot = WorkerSlot::acquire()?;
        let (tx, rx) = mpsc::channel::<Job>();
        let (ready_tx, ready_rx) = mpsc::channel::<std::result::Result<InterruptState, String>>();
        let deadline_ms = Arc::new(AtomicU64::new(
            (now_ms() + initial_timeout.as_millis() as u64).min(u64::MAX),
        ));
        let interrupt_state = InterruptState {
            cancel: net::CancelToken::new(),
            deadline_ms: deadline_ms.clone(),
        };
        let interrupt_for_thread = interrupt_state.clone();
        let handle = std::thread::Builder::new()
            .name(format!("dv-custom-js-{}", kind.as_str()))
            .stack_size(2 * 1024 * 1024)
            .spawn(move || {
                let shared: SharedHost = Rc::new(RefCell::new(HostState {
                    cache: cache::Cache::new(cache_path),
                    active: false,
                    kind,
                    policy: NetworkPolicy::new(Vec::new(), false, String::new()),
                    cancel: net::CancelToken::new(),
                    deadline: Instant::now(),
                    state,
                    caps: Value::Null,
                    enforce_caps: false,
                }));
                let runtime = match Runtime::new() {
                    Ok(runtime) => runtime,
                    Err(err) => {
                        let _ = ready_tx.send(Err(format!("JS 运行时创建失败：{err}")));
                        return;
                    }
                };
                runtime.set_memory_limit(JS_MEMORY_LIMIT);
                runtime.set_max_stack_size(JS_STACK_LIMIT);
                let interrupt_check = interrupt_for_thread.clone();
                runtime.set_interrupt_handler(Some(Box::new(move || interrupt_check.expired())));
                let context = match Context::full(&runtime) {
                    Ok(context) => context,
                    Err(err) => {
                        let _ = ready_tx.send(Err(format!("JS 上下文创建失败：{err}")));
                        return;
                    }
                };
                let init_result = context.with(|ctx| -> std::result::Result<(), String> {
                    install_native(&ctx, shared.clone()).map_err(|e| format!("安装宿主桥接失败：{e}"))?;
                    ctx.eval::<(), _>(crate::custom::dom::PRELUDE).map_err(|e| format!("DOM 前导失败：{e}"))?;
                    ctx.eval::<(), _>(HOST_PRELUDE).map_err(|e| format!("宿主前导失败：{e}"))?;
                    let source_text = std::str::from_utf8(&source)
                        .map_err(|_| "源文件不是 UTF-8".to_string())?;
                    ctx.eval::<(), _>(source_text).map_err(|e| {
                        let exception = ctx.catch();
                        let message = exception
                            .as_exception()
                            .and_then(|ex| ex.message())
                            .unwrap_or_else(|| e.to_string());
                        format!("源脚本注册失败：{message}")
                    })?;
                    Ok(())
                });
                if let Err(message) = init_result {
                    let _ = ready_tx.send(Err(message));
                    return;
                }
                let _ = ready_tx.send(Ok(interrupt_for_thread.clone()));
                while let Ok(job) = rx.recv() {
                    {
                        let mut host = shared.borrow_mut();
                        host.active = true;
                        host.policy = job.policy;
                        host.cancel = job.cancel.clone();
                        host.deadline = job.deadline;
                        host.caps = job.caps.clone();
                        host.enforce_caps = job.enforce_caps;
                    }
                    interrupt_for_thread.deadline_ms.store(
                        now_ms().saturating_add(job.deadline.saturating_duration_since(Instant::now()).as_millis() as u64),
                        Ordering::Relaxed,
                    );
                    let req_json = serde_json::to_string(&job.req).unwrap_or_else(|_| "{}".into());
                    let settings_json = serde_json::to_string(&job.settings).unwrap_or_else(|_| "{}".into());
                    let caps_json = serde_json::to_string(&job.caps).unwrap_or_else(|_| "{}".into());
                    let enforce_json = if job.enforce_caps { "true" } else { "false" };
                    let script = format!(
                        "globalThis.__dv_invoke({}, {}, {}, {}, {}, {})",
                        json_str(kind.as_str()),
                        json_str(&job.method),
                        json_str(&req_json),
                        json_str(&settings_json),
                        json_str(&caps_json),
                        enforce_json,
                    );
                    let outcome = context.with(|ctx| -> std::result::Result<String, String> {
                        let promise: Promise = ctx
                            .eval(script)
                            .map_err(|e| js_failure(&ctx, e))?;
                        promise.finish::<String>().map_err(|e| js_failure(&ctx, e))
                    });
                    let result = match outcome {
                        Ok(text) => parse_invoke_result(&text),
                        Err(message) => {
                            let interrupted = interrupt_for_thread.expired();
                            if interrupted {
                                if job.cancel.is_cancelled() {
                                    Err(MediaError::Custom {
                                        code: "CANCELLED".into(),
                                        message: "脚本已取消".into(),
                                        retryable: false,
                                    })
                                } else {
                                    Err(MediaError::Custom {
                                        code: "TIMEOUT".into(),
                                        message: "脚本执行超时".into(),
                                        retryable: true,
                                    })
                                }
                            } else if message.contains("out of memory") || message.contains("memory") {
                                Err(MediaError::Custom {
                                    code: "SCRIPT_OOM".into(),
                                    message: format!("脚本超过 {} MiB 内存上限", JS_MEMORY_LIMIT / (1024 * 1024)),
                                    retryable: false,
                                })
                            } else {
                                Err(MediaError::Custom {
                                    code: "SCRIPT_ERROR".into(),
                                    message: message.chars().take(200).collect(),
                                    retryable: false,
                                })
                            }
                        }
                    };
                    {
                        let mut host = shared.borrow_mut();
                        host.active = false;
                    }
                    let _ = job.reply.send(result);
                }
            })
            .map_err(|err| MediaError::Other(format!("无法启动脚本线程：{err}")))?;
        match ready_rx.recv_timeout(Duration::from_secs(5)) {
            Ok(Ok(interrupt)) => Ok(Self { tx: Some(tx), interrupt, handle: Some(handle), _slot: slot }),
            Ok(Err(message)) => {
                let _ = handle.join();
                Err(MediaError::Custom {
                    code: "SCRIPT_REGISTER_FAILED".into(),
                    message: message.chars().take(200).collect(),
                    retryable: false,
                })
            }
            Err(_) => {
                let _ = handle.join();
                Err(MediaError::Other("脚本运行时初始化超时".into()))
            }
        }
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        self.interrupt.cancel.cancel();
        self.interrupt.deadline_ms.store(0, Ordering::Relaxed);
        // 先关闭发送端，空闲在 rx.recv() 的线程才会立刻醒来退出。
        let _ = self.tx.take();
        // 给线程一个很短的收尾窗口：空闲线程与被打断的 JS 通常毫秒级退出，
        // 能 join 就清理干净；卡在阻塞宿主调用里的线程不无限等待，槽位已经由
        // `_slot` 在本对象析构时归还。窗口保持很小：`reset_worker()` 是在持有
        // worker 锁（外层还有 hub 写锁）时 drop 掉的，等太久会挡住其它源的查询。
        let Some(handle) = self.handle.take() else { return };
        let deadline = Instant::now() + Duration::from_millis(20);
        while !handle.is_finished() && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(2));
        }
        if handle.is_finished() {
            let _ = handle.join();
        }
    }
}

fn parse_invoke_result(text: &str) -> Result<Value> {
    let value: Value = serde_json::from_str(text).map_err(|_| MediaError::Custom {
        code: "INVALID_RESPONSE".into(),
        message: "脚本返回值无法序列化".into(),
        retryable: false,
    })?;
    if value.get("ok").and_then(Value::as_bool) == Some(true) {
        return Ok(value.get("data").cloned().unwrap_or(Value::Null));
    }
    let error = value.get("error").cloned().unwrap_or(Value::Null);
    let code = error.get("code").and_then(Value::as_str).unwrap_or("SCRIPT_ERROR").to_string();
    let message = error
        .get("message")
        .and_then(Value::as_str)
        .unwrap_or("脚本执行失败")
        .to_string();
    let retryable = error
        .get("details")
        .and_then(|details| details.get("recoverable"))
        .and_then(Value::as_bool)
        .unwrap_or(false)
        || matches!(code.as_str(), "NETWORK" | "TIMEOUT" | "RATE_LIMITED");
    Err(MediaError::Custom { code, message, retryable })
}

/// 把 rquickjs 的错误翻成能看懂的文案。
///
/// Error::Exception 的 Display 只有「Exception generated by QuickJS」，
/// 真正的 message / code 要用 ctx.catch() 取出来；Error::WouldBlock 是
/// 脚本等到了一个没人会完成的 Promise（宿主不提供异步回调）。
fn js_failure(ctx: &rquickjs::Ctx<'_>, err: rquickjs::Error) -> String {
    if matches!(err, rquickjs::Error::WouldBlock) {
        return "脚本等待的 Promise 没有结果（宿主不提供异步回调）".to_string();
    }
    if matches!(err, rquickjs::Error::Exception) {
        let caught = ctx.catch();
        if let Some(exception) = caught.as_exception() {
            let message = exception.message().unwrap_or_default();
            let code = caught
                .as_object()
                .and_then(|object| object.get::<_, Option<String>>("code").ok())
                .flatten()
                .filter(|value| !value.is_empty());
            return match (message.is_empty(), code) {
                (true, Some(code)) => format!("脚本报错（{code}）"),
                (true, None) => "脚本报错（没有给出原因）".to_string(),
                (false, Some(code)) => format!("脚本报错（{code}）：{message}"),
                (false, None) => format!("脚本报错：{message}"),
            };
        }
        if let Some(obj) = caught.as_object() {
            let code = obj
                .get::<_, Option<String>>("code")
                .ok()
                .flatten()
                .filter(|value| !value.is_empty());
            let message = obj
                .get::<_, Option<String>>("message")
                .ok()
                .flatten()
                .unwrap_or_default();
            if !message.is_empty() || code.is_some() {
                return match (message.is_empty(), code) {
                    (true, Some(code)) => format!("脚本报错（{code}）"),
                    (false, Some(code)) => format!("脚本报错（{code}）：{message}"),
                    _ => format!("脚本报错：{message}"),
                };
            }
        }
        if let Some(text) = caught.as_string().and_then(|s| s.to_string().ok()) {
            let text = text.trim();
            if !text.is_empty() {
                return format!("脚本报错：{text}");
            }
        }
    }
    format!("脚本执行失败：{err}")
}

fn json_str(value: &str) -> String {
    serde_json::to_string(value).unwrap_or_else(|_| "\"\"".into())
}

/// 注册沙箱：无网络、无存储、无浏览器，只允许脚本调用一次 define / registerSource。
pub fn inspect_registration(bytes: &[u8], timeout: Duration) -> Result<RegisteredScript> {
    if bytes.len() > MAX_SCRIPT_BYTES {
        return Err(MediaError::Custom {
            code: "SCRIPT_TOO_LARGE".into(),
            message: "脚本超过 5 MiB 上限".into(),
            retryable: false,
        });
    }
    let text = std::str::from_utf8(bytes.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(bytes))
        .map_err(|_| MediaError::Custom {
            code: "UNKNOWN_WRAPPER".into(),
            message: "收到未支持的封装，未找到可读的站点配置".into(),
            retryable: false,
        })?;
    let deadline = Instant::now() + timeout;
    let runtime = Runtime::new().map_err(|err| MediaError::Other(format!("JS 运行时创建失败：{err}")))?;
    runtime.set_memory_limit(JS_MEMORY_LIMIT);
    runtime.set_max_stack_size(JS_STACK_LIMIT);
    let deadline_ms = Arc::new(AtomicU64::new(now_ms().saturating_add(timeout.as_millis() as u64)));
    let interrupt = InterruptState { cancel: net::CancelToken::new(), deadline_ms: deadline_ms.clone() };
    runtime.set_interrupt_handler(Some(Box::new(move || interrupt.expired())));
    let context = Context::full(&runtime).map_err(|err| MediaError::Other(format!("JS 上下文创建失败：{err}")))?;
    let state = Arc::new(Mutex::new(InstanceState::default()));
    let shared: SharedHost = Rc::new(RefCell::new(HostState {
        cache: cache::Cache::default(),
        active: false,
        kind: ScriptKind::DvPlayer,
        policy: NetworkPolicy::new(Vec::new(), false, String::new()),
        cancel: net::CancelToken::new(),
        deadline,
        state,
        caps: Value::Null,
        enforce_caps: false,
    }));
    let outcome = context.with(|ctx| -> std::result::Result<Value, String> {
        install_native(&ctx, shared.clone()).map_err(|e| format!("安装宿主桥接失败：{e}"))?;
        ctx.eval::<(), _>(crate::custom::dom::PRELUDE).map_err(|e| format!("DOM 前导失败：{e}"))?;
        ctx.eval::<(), _>(HOST_PRELUDE).map_err(|e| format!("宿主前导失败：{e}"))?;
        if let Err(err) = ctx.eval::<(), _>(text) {
            let exception = ctx.catch();
            let message = exception
                .as_exception()
                .and_then(|ex| ex.message())
                .unwrap_or_else(|| err.to_string());
            return Err(format!("源脚本执行失败：{message}"));
        }
        let has_dvp = ctx
            .eval::<bool, _>("Boolean(globalThis.__dv_dvp_def)")
            .map_err(|e| format!("读取注册结果失败：{e}"))?;
        if !has_dvp {
            return Err("未找到 dvplayer.registerSource 定义".into());
        }
        let serialized: Option<String> = ctx
            .eval("globalThis.__dv_serialize_def('dvplayer')")
            .map_err(|e| format!("序列化源定义失败：{e}"))?;
        let Some(serialized) = serialized else {
            return Err("源定义不可读取".into());
        };
        if serialized.len() > 2 * 1024 * 1024 {
            return Err("源定义过大".into());
        }
        let value: Value = serde_json::from_str(&serialized).map_err(|_| "源定义不是 JSON 结构".to_string())?;
        Ok(json!({ "definition": value }))
    });
    match outcome {
        Ok(value) => Ok(RegisteredScript {
            kind: ScriptKind::DvPlayer,
            definition: value.get("definition").cloned().unwrap_or(Value::Null),
        }),
        Err(message) => Err(MediaError::Custom {
            code: if Instant::now() >= deadline {
                "TIMEOUT".into()
            } else {
                "SCRIPT_REGISTER_FAILED".into()
            },
            message: message.chars().take(200).collect(),
            retryable: false,
        }),
    }
}

/// 单实例脚本运行时。方法调用串行走一个专属线程；超时后取消并换新线程。
pub struct JsInstance {
    cache_path: Option<std::path::PathBuf>,
    kind: ScriptKind,
    source: Arc<Vec<u8>>,
    state: Arc<Mutex<InstanceState>>,
    worker: Mutex<Option<Worker>>,
    initialized: AtomicBool,
}

impl JsInstance {
    pub fn new(kind: ScriptKind, source: Vec<u8>, state: Arc<Mutex<InstanceState>>) -> Self {
        Self {
            kind,
            source: Arc::new(source),
            cache_path: None,
            state,
            worker: Mutex::new(None),
            initialized: AtomicBool::new(false),
        }
    }

    pub(super) fn with_cache(mut self, path: std::path::PathBuf) -> Self {
        self.cache_path = Some(path);
        self
    }

    pub fn kind(&self) -> ScriptKind {
        self.kind
    }

    /// 同实例的有界并行读 worker：共享实例状态，但独立 QuickJS 上下文。
    pub fn fork(&self) -> Result<Self> {
        let mut peer = Self::new(self.kind, (*self.source).clone(), self.state.clone());
        peer.cache_path = self.cache_path.clone();
        peer.ensure_started()?;
        Ok(peer)
    }

    pub fn ensure_started(&self) -> Result<()> {
        let mut guard = self.worker.lock().unwrap_or_else(|p| p.into_inner());
        if guard.is_some() {
            return Ok(());
        }
        let worker = Worker::spawn(self.kind, self.source.clone(), self.state.clone(), self.cache_path.clone(), REGISTER_TIMEOUT)?;
        *guard = Some(worker);
        self.initialized.store(true, Ordering::Relaxed);
        Ok(())
    }

    pub fn call(
        &self,
        method: &str,
        req: Value,
        settings: Value,
        caps: Value,
        enforce_caps: bool,
        policy: NetworkPolicy,
        cancel: net::CancelToken,
        timeout: Duration,
    ) -> Result<Value> {
        self.ensure_started()?;
        let (tx, interrupt) = {
            let guard = self.worker.lock().unwrap_or_else(|p| p.into_inner());
            let Some(worker) = guard.as_ref() else {
                return Err(MediaError::Other("脚本运行时未启动".into()));
            };
            let Some(tx) = worker.tx.as_ref() else {
                return Err(MediaError::Other("脚本运行时未启动".into()));
            };
            (tx.clone(), worker.interrupt.clone())
        };
        let deadline = Instant::now() + timeout;
        let (reply_tx, reply_rx) = mpsc::channel();
        let job = Job { method: method.to_string(), req, settings, caps, enforce_caps, policy, cancel: cancel.clone(), deadline, reply: reply_tx };
        if tx.send(job).is_err() {
            drop(tx);
            self.reset_worker();
            return Err(MediaError::Custom {
                code: "SCRIPT_ERROR".into(),
                message: "脚本运行时不可用".into(),
                retryable: false,
            });
        }
        match reply_rx.recv_timeout(timeout + Duration::from_millis(400)) {
            Ok(result) => result,
            Err(_) => {
                cancel.cancel();
                interrupt.cancel.cancel();
                interrupt.deadline_ms.store(now_ms(), Ordering::Relaxed);
                drop(tx);
                self.reset_worker();
                if cancel.is_cancelled() {
                    Err(MediaError::Custom {
                        code: "CANCELLED".into(),
                        message: "脚本已取消".into(),
                        retryable: false,
                    })
                } else {
                    Err(MediaError::Custom {
                        code: "TIMEOUT".into(),
                        message: "脚本执行超时".into(),
                        retryable: true,
                    })
                }
            }
        }
    }

    fn reset_worker(&self) {
        let mut guard = self.worker.lock().unwrap_or_else(|p| p.into_inner());
        *guard = None;
    }
}

impl Drop for JsInstance {
    fn drop(&mut self) {
        self.reset_worker();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SCRIPT: &[u8] = br#"
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.loop", name: "Loop", version: "1",
  libraries: async () => [], list: async (env, req) => {
    if (req.slow) { while (true) {} }
    return { items: [{ id: "1", title: "ok", kind: "movie" }], nextCursor: null };
  },
  detail: async () => ({}), play: async () => ({ sources: [] })
});
"#;

    #[test]
    fn dead_loop_times_out_and_runtime_recovers() {
        let state = Arc::new(Mutex::new(InstanceState::default()));
        let instance = JsInstance::new(ScriptKind::DvPlayer, SCRIPT.to_vec(), state);
        instance.ensure_started().unwrap();
        let policy = NetworkPolicy::new(Vec::new(), false, String::new());
        let err = instance
            .call(
                "list",
                json!({ "slow": true }),
                json!({}),
                json!({}),
                false,
                policy.clone(),
                net::CancelToken::new(),
                Duration::from_millis(200),
            )
            .unwrap_err();
        assert_eq!(err.to_string().contains("超时"), true, "{err}");
        let ok = instance
            .call(
                "list",
                json!({ "slow": false }),
                json!({}),
                json!({}),
                false,
                policy,
                net::CancelToken::new(),
                Duration::from_secs(2),
            )
            .unwrap();
        assert_eq!(ok["items"][0]["title"], "ok");
    }

    #[test]
    fn cancel_interrupts_busy_loop() {
        let state = Arc::new(Mutex::new(InstanceState::default()));
        let instance = JsInstance::new(ScriptKind::DvPlayer, SCRIPT.to_vec(), state);
        instance.ensure_started().unwrap();
        let policy = NetworkPolicy::new(Vec::new(), false, String::new());
        let cancel = net::CancelToken::new();
        let cancel_later = cancel.clone();
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(80));
            cancel_later.cancel();
        });
        let err = instance
            .call(
                "list",
                json!({ "slow": true }),
                json!({}),
                json!({}),
                false,
                policy,
                cancel,
                Duration::from_secs(5),
            )
            .unwrap_err();
        assert!(err.to_string().contains("取消"), "{err}");
    }

    #[test]
    fn browser_gap_and_site_verification_prompt_keep_their_errors() {
        let browser_script = br#"
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.browser", name: "Browser", version: "1",
  libraries: async () => [], list: async (env) => { env.browser.run({ url: "https://example.com" }); },
  detail: async () => ({}), play: async () => ({ sources: [] })
});
"#;
        let state = Arc::new(Mutex::new(InstanceState::default()));
        let instance = JsInstance::new(ScriptKind::DvPlayer, browser_script.to_vec(), state);
        instance.ensure_started().unwrap();
        let policy = NetworkPolicy::new(Vec::new(), false, String::new());
        let err = instance
            .call("list", json!({}), json!({}), json!({}), false, policy.clone(), net::CancelToken::new(), Duration::from_secs(2))
            .unwrap_err();
        assert!(err.to_string().contains("隔离浏览器会话"), "{err}");

        let prompt_script = r#"
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.prompt", name: "Prompt", version: "1",
  libraries: async () => [], list: async () => ({ items: [], nextCursor: null }),
  search: async (env) => { env.fail("INTERACTION_REQUIRED", "官网搜索要求验证码", { recoverable: true }); },
  detail: async () => ({}), play: async () => ({ sources: [] })
});
"#
        .as_bytes()
        .to_vec();
        let state = Arc::new(Mutex::new(InstanceState::default()));
        let instance = JsInstance::new(ScriptKind::DvPlayer, prompt_script, state);
        instance.ensure_started().unwrap();
        let err = instance
            .call("search", json!({ "query": "x" }), json!({}), json!({}), false, policy, net::CancelToken::new(), Duration::from_secs(2))
            .unwrap_err();
        match err {
            MediaError::Custom { code, message, retryable } => {
                assert_eq!(code, "INTERACTION_REQUIRED");
                assert!(message.contains("验证码"), "{message}");
                assert!(retryable);
            }
            other => panic!("unexpected error {other:?}"),
        }
    }

    #[test]
    fn v2_optional_methods_dispatch_and_unknown_methods_fail() {
        let script = br#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.v2", name: "V2", version: "1",
  home: async (env, req) => ({ items: [{ id: req.id }] }),
  filters: async () => [{ id: "genre", title: "Genre" }],
  image: async (env, req) => ({ url: req.url, headers: { "X-Test": "yes" } }),
  libraries: async () => [], list: async () => ({ items: [] }),
  detail: async () => ({}), play: async () => ({ sources: [] })
});
"#;
        let state = Arc::new(Mutex::new(InstanceState::default()));
        let instance = JsInstance::new(ScriptKind::DvPlayer, script.to_vec(), state);
        instance.ensure_started().unwrap();
        let policy = NetworkPolicy::new(Vec::new(), false, String::new());
        let call = |method: &str, req: Value| {
            instance.call(
                method,
                req,
                json!({}),
                json!({}),
                false,
                policy.clone(),
                net::CancelToken::new(),
                Duration::from_secs(2),
            )
        };
        assert_eq!(call("home", json!({ "id": "home-1" })).unwrap()["items"][0]["id"], "home-1");
        assert_eq!(call("filters", json!({})).unwrap()[0]["id"], "genre");
        assert_eq!(call("image", json!({ "url": "https://img.example/x.png" })).unwrap()["headers"]["X-Test"], "yes");
        assert!(call("unknown", json!({})).is_err());
    }
}
