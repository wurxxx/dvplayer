//! 自定义源的 FFI / JNI 入口操作。
//!
//! `call(op, payloadJson, key)`：`key` 单独传入，不进入普通 JSON、日志或响应；
//! 响应只返回非敏感元数据、逐项探测结果和新的 `SourceConfig` 引用字段。

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use base64::Engine as _;
use serde_json::{json, Value};
use zeroize::Zeroizing;

use crate::custom::crypto;
use crate::custom::dvplayer;
use crate::custom::format::{self, Outcome};
use crate::custom::js::{self, JsInstance};
use crate::custom::net::{self, CancelToken, HttpRequestSpec, NetworkPolicy, RequestContext};
use crate::custom::store::{
    self, AssetManifest, FieldOption, InstanceState, SettingsField, StagingMeta, TvBoxLiveSummary,
};
use crate::custom::tvbox::{self, TvBoxAdapter};
use crate::error::{MediaError, Result};

static CANCEL_TOKENS: Mutex<BTreeMap<String, CancelToken>> = Mutex::new(BTreeMap::new());

#[cfg(test)]
pub(crate) static API_TEST_LOOPBACK: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

fn new_policy(hosts: impl IntoIterator<Item = String>, allow_http: bool, proxy: String) -> NetworkPolicy {
    let policy = NetworkPolicy::new(hosts, allow_http, proxy);
    #[cfg(test)]
    {
        if API_TEST_LOOPBACK.load(std::sync::atomic::Ordering::Relaxed) {
            return policy.with_loopback();
        }
    }
    policy
}

fn register_cancel(request_id: Option<&str>) -> CancelToken {
    let token = CancelToken::new();
    if let Some(id) = request_id.filter(|s| !s.is_empty() && s.len() <= 128) {
        CANCEL_TOKENS.lock().unwrap_or_else(|p| p.into_inner()).insert(id.to_string(), token.clone());
    }
    token
}

fn unregister_cancel(request_id: Option<&str>) {
    if let Some(id) = request_id {
        CANCEL_TOKENS.lock().unwrap_or_else(|p| p.into_inner()).remove(id);
    }
}

/// 统一入口。`key` 可为空；密钥只在处理 DVENC 解锁时使用。
pub fn call(op: &str, payload: &str, key: Option<&str>) -> Result<Value> {
    let value: Value = if payload.trim().is_empty() {
        json!({})
    } else {
        serde_json::from_str(payload).map_err(|_| MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "参数格式不正确".into(),
            retryable: false,
        })?
    };
    let key = key.filter(|s| !s.trim().is_empty()).map(|s| Zeroizing::new(s.trim().to_string()));
    match op {
        "preview" => preview(&value, key.as_ref()),
        "selectWarehouse" => select_warehouse(&value, key.as_ref()),
        "probe" => probe(&value, key.as_ref()),
        "confirm" => confirm(&value, key.as_ref()),
        "unlock" => unlock(&value, key.as_ref()),
        "lock" => lock(&value),
        "updateSettings" => update_settings(&value),
        "instanceInfo" => instance_info(&value),
        "refresh" => refresh(&value, key.as_ref()),
        "updateAsset" => update_asset(&value, key.as_ref()),
        "removeInstance" => remove_instance(&value),
        "allowHost" => allow_host(&value),
        "importLives" => import_lives_op(&value),
        "cancel" => {
            if let Some(id) = value.get("requestId").and_then(Value::as_str) {
                if let Some(token) = CANCEL_TOKENS.lock().unwrap_or_else(|p| p.into_inner()).get(id).cloned() {
                    token.cancel();
                    return Ok(json!({ "cancelled": true }));
                }
            }
            Ok(json!({ "cancelled": false }))
        }
        "listAssets" => {
            let data_dir = data_dir_of(&value)?;
            let assets: Vec<Value> = store::list_assets(&data_dir)?
                .into_iter()
                .map(|m| store::public_manifest(&m))
                .collect();
            Ok(json!({ "assets": assets }))
        }
        "exportCustomSources" => export_custom_sources(&value),
        "applyCustomSources" => apply_custom_sources(&value, key.as_ref()),
        "diagnostics" => diagnostics(&value),
        "generateKey" => Ok(json!({ "key": crypto::generate_key_b64()? })),
        _ => Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "不支持的自定义源操作".into(),
            retryable: false,
        }),
    }
}

fn data_dir_of(value: &Value) -> Result<String> {
    let dir = value.get("dataDir").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if dir.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少应用数据目录".into(),
            retryable: false,
        });
    }
    Ok(dir)
}

fn decode_base64(value: &Value, field: &str) -> Result<Vec<u8>> {
    let text = value.get(field).and_then(Value::as_str).unwrap_or("").trim();
    if text.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: format!("缺少 {field}"),
            retryable: false,
        });
    }
    base64::engine::general_purpose::STANDARD
        .decode(text)
        .or_else(|_| base64::engine::general_purpose::URL_SAFE.decode(text))
        .map_err(|_| MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "Base64 内容无效".into(),
            retryable: false,
        })
}

fn valid_user_agent(value: &Value) -> Result<String> {
    let text = value.get("userAgent").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if text.len() > 512 || text.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0) {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "User-Agent 无效".into(),
            retryable: false,
        });
    }
    Ok(text)
}

fn fetch_subscription(
    url_text: &str,
    allow_http: bool,
    user_agent: &str,
    etag: Option<&str>,
    last_modified: Option<&str>,
    proxy: &str,
    request_id: Option<&str>,
) -> Result<net::HttpResponse> {
    let parsed = url::Url::parse(url_text.trim()).map_err(|_| MediaError::Custom {
        code: "INVALID_URL".into(),
        message: "订阅地址格式无效".into(),
        retryable: false,
    })?;
    let host = parsed.host_str().ok_or_else(|| MediaError::Custom {
        code: "INVALID_URL".into(),
        message: "订阅地址缺少主机".into(),
        retryable: false,
    })?;
    let policy = new_policy(vec![host.to_string()], allow_http, proxy.to_string()).with_public_redirects();
    let cancel = register_cancel(request_id);
    let deadline = Instant::now() + Duration::from_secs(20);
    let ctx = RequestContext { policy: &policy, cancel: &cancel, deadline };
    let mut headers = vec![("Accept".into(), "application/json, text/plain, */*".into())];
    if !user_agent.is_empty() {
        headers.push(("User-Agent".into(), user_agent.to_string()));
    }
    if let Some(etag) = etag.filter(|s| !s.is_empty()) {
        headers.push(("If-None-Match".into(), etag.to_string()));
    }
    if let Some(last_modified) = last_modified.filter(|s| !s.is_empty()) {
        headers.push(("If-Modified-Since".into(), last_modified.to_string()));
    }
    let spec = HttpRequestSpec {
        method: "GET".into(),
        url: parsed.to_string(),
        headers,
        body: None,
        timeout: Duration::from_secs(15),
        max_bytes: format::MAX_INPUT_BYTES,
    };
    let response = net::send(&ctx, &spec);
    unregister_cancel(request_id);
    let response = response?;
    if !(200..300).contains(&response.status) && response.status != 304 {
        return Err(MediaError::Custom {
            code: "NETWORK".into(),
            message: format!("订阅地址返回 HTTP {}", response.status),
            retryable: response.status == 429 || response.status >= 500,
        });
    }
    Ok(response)
}

fn preview(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    store::cleanup_stages(&data_dir);
    let source = value.get("source").and_then(Value::as_str).unwrap_or("file");
    let allow_http = value.get("allowHttp").and_then(Value::as_bool).unwrap_or(false);
    let user_agent = valid_user_agent(value)?;
    let request_id = value.get("requestId").and_then(Value::as_str);
    let proxy = value.get("proxy").and_then(Value::as_str).unwrap_or("").to_string();
    let (input_name, bytes, source_url, etag, last_modified, response_type_base, base_url) = match source {
        "url" => {
            let url = value.get("url").and_then(Value::as_str).unwrap_or("").trim().to_string();
            if url.is_empty() {
                return Err(MediaError::Custom {
                    code: "INVALID_ARGUMENT".into(),
                    message: "缺少订阅地址".into(),
                    retryable: false,
                });
            }
            if url.to_ascii_lowercase().starts_with("http://") && !allow_http {
                return Err(http_confirm_needed());
            }
            let response = fetch_subscription(&url, allow_http, &user_agent, None, None, &proxy, request_id)?;
            let hint = format::response_type_hint(&response.body);
            let final_url = response.url.clone();
            let etag = response.headers.get("etag").cloned();
            let last_modified = response.headers.get("last-modified").cloned();
            let host = net::host_of(&final_url).unwrap_or_else(|| "订阅".into());
            (
                host,
                response.body,
                Some(url),
                etag,
                last_modified,
                hint.to_string(),
                Some(final_url),
            )
        }
        _ => {
            let name = value.get("name").and_then(Value::as_str).unwrap_or("").chars().take(200).collect::<String>();
            let bytes = decode_base64(value, "contentBase64")?;
            (name, bytes, None, None, None, String::new(), None)
        }
    };
    let outcome = format::analyze_input(
        &input_name,
        &bytes,
        key,
        allow_http,
        user_agent,
        source_url.clone(),
        etag,
        last_modified,
        base_url.as_deref(),
    )?;
    match outcome {
        Outcome::Locked { fingerprint, size } => Ok(json!({
            "ok": true,
            "locked": true,
            "encrypted": true,
            "needsKey": true,
            "canConfirm": false,
            "fingerprint": fingerprint,
            "size": size,
            "format": "encrypted",
            "responseType": "encrypted",
        })),
        Outcome::Ready(analysis) => {
            let response_type = if response_type_base.is_empty() || response_type_base == "json" {
                analysis.response_type.clone()
            } else if response_type_base == "html" {
                "html".to_string()
            } else {
                analysis.response_type.clone()
            };
            let meta = store::create_stage(
                &data_dir,
                &analysis.package,
                &analysis.manifest,
                &input_name,
                analysis.manifest.encrypted,
            )?;
            let mut preview = format::preview_json(&meta, &meta.stage_id, &response_type);
            preview["locked"] = json!(false);
            preview["encrypted"] = json!(analysis.manifest.encrypted);
            preview["signaturePresent"] = json!(analysis.signature_present);
            let duplicates: Vec<Value> = store::list_assets(&data_dir)?
                .into_iter()
                .filter(|asset| asset.fingerprint == analysis.manifest.fingerprint)
                .map(|asset| json!({ "assetId": asset.asset_id, "displayName": asset.display_name }))
                .collect();
            preview["duplicateAssets"] = json!(duplicates);
            Ok(preview)
        }
    }
}

fn http_confirm_needed() -> MediaError {
    MediaError::Custom {
        code: "HTTP_CONFIRM_REQUIRED".into(),
        message: "该地址使用明文 HTTP，需确认允许后重试".into(),
        retryable: false,
    }
}

fn select_warehouse(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let stage_id = value.get("stagingId").and_then(Value::as_str).unwrap_or("");
    let index = value.get("index").and_then(Value::as_u64).unwrap_or(0) as usize;
    let allow_http = value.get("allowHttp").and_then(Value::as_bool).unwrap_or(false);
    let (meta, package) = store::read_stage(&data_dir, stage_id)?;
    let source_bytes = stage_source_bytes(&meta, &package, key)?;
    let text = std::str::from_utf8(&source_bytes).map_err(|_| MediaError::Custom {
        code: "INVALID_CONFIG".into(),
        message: "配置不是 UTF-8 文本".into(),
        retryable: false,
    })?;
    let cfg: Value = serde_json::from_str(text).map_err(|_| MediaError::Custom {
        code: "INVALID_CONFIG".into(),
        message: "配置不是有效 JSON".into(),
        retryable: false,
    })?;
    let urls = cfg.get("urls").and_then(Value::as_array).ok_or_else(|| MediaError::Custom {
        code: "NOT_FOUND".into(),
        message: "配置没有多仓入口".into(),
        retryable: false,
    })?;
    let Some(entry) = urls.get(index) else {
        return Err(MediaError::Custom {
            code: "NOT_FOUND".into(),
            message: "所选仓库不存在".into(),
            retryable: false,
        });
    };
    let raw_url = match entry {
        Value::String(text) => text.clone(),
        Value::Object(map) => map.get("url").and_then(Value::as_str).unwrap_or("").to_string(),
        _ => String::new(),
    };
    let resolved = if url::Url::parse(&raw_url).is_ok() {
        raw_url
    } else if !meta.manifest.source_url.is_empty() {
        net::resolve_url(&raw_url, Some(&meta.manifest.source_url))?
    } else {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "本地配置里的相对仓库地址无效，需要完整地址".into(),
            retryable: false,
        });
    };
    let warehouse_name = entry
        .get("name")
        .and_then(Value::as_str)
        .unwrap_or("仓库")
        .chars()
        .take(80)
        .collect::<String>();
    if resolved.to_ascii_lowercase().starts_with("http://") && !allow_http {
        return Err(http_confirm_needed());
    }
    let user_agent = meta.manifest.user_agent.clone();
    let proxy = value.get("proxy").and_then(Value::as_str).unwrap_or("").to_string();
    let response = fetch_subscription(
        &resolved,
        allow_http,
        &user_agent,
        None,
        None,
        &proxy,
        value.get("requestId").and_then(Value::as_str),
    )?;
    let base = response.url.clone();
    let response_type = format::response_type_hint(&response.body).to_string();
    let outcome = format::analyze_input(
        &warehouse_name,
        &response.body,
        key,
        allow_http,
        user_agent,
        Some(resolved),
        response.headers.get("etag").cloned(),
        response.headers.get("last-modified").cloned(),
        Some(base.as_str()),
    )?;
    let Outcome::Ready(analysis) = outcome else {
        return Err(MediaError::Custom {
            code: "KEY_REQUIRED".into(),
            message: "仓库内容已加密，需要输入导入密钥".into(),
            retryable: false,
        });
    };
    let new_meta = store::create_stage(
        &data_dir,
        &analysis.package,
        &analysis.manifest,
        &warehouse_name,
        analysis.manifest.encrypted,
    )?;
    let mut preview = format::preview_json(&new_meta, &new_meta.stage_id, &response_type);
    preview["warehouseParent"] = json!(meta.warehouse_parent);
    preview["locked"] = json!(false);
    store::delete_stage(&data_dir, stage_id);
    Ok(preview)
}

fn stage_source_bytes(meta: &StagingMeta, package: &[u8], key: Option<&Zeroizing<String>>) -> Result<Vec<u8>> {
    if !meta.manifest.encrypted {
        if store::sha256_hex(package) != meta.manifest.fingerprint {
            return Err(MediaError::Custom {
                code: "CORRUPT_PACKAGE".into(),
                message: "暂存内容与指纹不一致".into(),
                retryable: false,
            });
        }
        return Ok(package.to_vec());
    }
    let builtin = if key.is_none() { crypto::builtin_key_text() } else { None };
    let key_text = key.or(builtin.as_ref()).ok_or_else(|| MediaError::Custom {
        code: "KEY_REQUIRED".into(),
        message: "无法打开加密源文件".into(),
        retryable: false,
    })?;
    let parsed = crypto::parse_key(key_text)?;
    let opened = crypto::open_container(package, &parsed)?;
    if store::sha256_hex(&opened.bytes) != meta.manifest.fingerprint {
        return Err(MediaError::Custom {
            code: "DECRYPT_FAILED".into(),
            message: "导入密钥不正确或文件已被篡改".into(),
            retryable: false,
        });
    }
    Ok(opened.bytes.to_vec())
}

#[derive(Default)]
struct ProbeReport {
    sites: Vec<Value>,
    lives: Vec<Value>,
    script: Option<Value>,
}

fn probe_payload(
    data_dir: &str,
    meta: &StagingMeta,
    source_bytes: &[u8],
    value: &Value,
    key: Option<&Zeroizing<String>>,
) -> Result<(ProbeReport, String, bool)> {
    let _ = key;
    let selected_sites: Vec<String> = value
        .get("selectedSites")
        .and_then(Value::as_array)
        .map(|list| list.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
        .unwrap_or_default();
    let selected_lives: Vec<usize> = value
        .get("selectedLives")
        .and_then(Value::as_array)
        .map(|list| list.iter().filter_map(|v| v.as_u64().map(|n| n as usize)).collect())
        .unwrap_or_default();
    let allow_http_confirmed = value.get("allowHttpConfirmed").and_then(Value::as_bool).unwrap_or(false);
    let proxy = value.get("proxy").and_then(Value::as_str).unwrap_or("").to_string();
    let mut report = ProbeReport::default();
    match meta.manifest.format.as_str() {
        "tvbox" => {
            let summary = meta.manifest.tvbox.as_ref().ok_or_else(|| MediaError::Custom {
                code: "INVALID_CONFIG".into(),
                message: "TVBox 配置快照缺失".into(),
                retryable: false,
            })?;
            let allow_http = allow_http_confirmed && meta.manifest.permissions.http;
            let mut hosts = store::manifest_hosts(&meta.manifest);
            for site in summary.sites.iter().filter(|s| selected_sites.iter().any(|k| k == &s.key)) {
                if let Some(host) = net::host_of(&site.api) {
                    if !hosts.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
                        hosts.push(host);
                    }
                }
            }
            let mut state = InstanceState::default();
            state.enabled_sites = selected_sites.clone();
            state.allow_http_confirmed = allow_http_confirmed;
            let mut probe_manifest = meta.manifest.clone();
            probe_manifest.allowed_hosts = hosts.clone();
            let has_supported_selection = summary.sites.iter().any(|s| {
                s.status == "supported" && selected_sites.iter().any(|k| k == &s.key)
            });
            let adapter = if has_supported_selection {
                let adapter = TvBoxAdapter::new(
                    probe_manifest,
                    Arc::new(Mutex::new(state)),
                    "probe".to_string(),
                    proxy.clone(),
                )?;
                #[cfg(test)]
                let adapter = if API_TEST_LOOPBACK.load(std::sync::atomic::Ordering::Relaxed) {
                    adapter.allow_loopback_for_tests()
                } else {
                    adapter
                };
                Some(adapter)
            } else {
                None
            };
            for key in &selected_sites {
                let site = summary.sites.iter().find(|s| &s.key == key);
                let result = match site {
                    None => Err(MediaError::Custom {
                        code: "NOT_FOUND".into(),
                        message: "站点不在配置中".into(),
                        retryable: false,
                    }),
                    Some(site) if site.status != "supported" => Err(MediaError::Custom {
                        code: "UNSUPPORTED".into(),
                        message: if site.reason.is_empty() { "站点不受支持".into() } else { site.reason.clone() },
                        retryable: false,
                    }),
                    Some(site) => match adapter.as_ref() {
                        Some(adapter) => adapter.probe_site(&site.key),
                        None => Err(MediaError::Custom {
                            code: "UNSUPPORTED".into(),
                            message: "站点不受支持".into(),
                            retryable: false,
                        }),
                    },
                };
                report.sites.push(match result {
                    Ok(()) => json!({ "key": key, "name": site.map(|s| s.name.clone()).unwrap_or_default(), "ok": true }),
                    Err(err) => json!({
                        "key": key,
                        "name": site.map(|s| s.name.clone()).unwrap_or_default(),
                        "ok": false,
                        "error": err.to_string(),
                    }),
                });
            }
            for index in &selected_lives {
                let Some(live) = summary.lives.get(*index) else {
                    report.lives.push(json!({ "index": index, "ok": false, "error": "直播条目不存在" }));
                    continue;
                };
                let policy = new_policy(
                    {
                        let mut all = hosts.clone();
                        if let Some(host) = net::host_of(&live.url) {
                            if !all.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
                                all.push(host);
                            }
                        }
                        all
                    },
                    allow_http,
                    proxy.clone(),
                );
                let cancel = CancelToken::new();
                let deadline = Instant::now() + Duration::from_secs(12);
                match tvbox::validate_live(&policy, live, &cancel, deadline) {
                    Ok((count, groups)) => report.lives.push(json!({
                        "index": index, "name": live.name, "ok": true,
                        "channelCount": count, "groups": groups,
                    })),
                    Err(error) => report.lives.push(json!({
                        "index": index, "name": live.name, "ok": false, "error": error,
                    })),
                }
            }
            return Ok((report, proxy, allow_http));
        }
        "dvplayer" => {
            let registered = js::inspect_registration(source_bytes, js::REGISTER_TIMEOUT)?;
            let definition = dvplayer::parse_definition(&registered.definition)?;
            definition.ensure_supported()?;
            let state = Arc::new(Mutex::new(InstanceState::default()));
            let script = JsInstance::new(js::ScriptKind::DvPlayer, source_bytes.to_vec(), state.clone());
            script.ensure_started()?;
            let adapter = dvplayer::DvPlayerAdapter::new(
                definition,
                script,
                meta.manifest.clone(),
                state,
                "probe".to_string(),
                proxy.clone(),
                data_dir.to_string(),
            );
            #[cfg(test)]
            let adapter = if API_TEST_LOOPBACK.load(std::sync::atomic::Ordering::Relaxed) {
                adapter.allow_loopback_for_tests()
            } else {
                adapter
            };
            let result = adapter.probe_libraries();
            report.script = Some(match result {
                Ok(()) => json!({ "ok": true }),
                Err(err) => json!({ "ok": false, "error": err.to_string() }),
            });
        }
        "playlist" => {
            let summary = meta.manifest.playlist.as_ref().ok_or_else(|| MediaError::Custom {
                code: "INVALID_CONFIG".into(),
                message: "直播清单快照缺失".into(),
                retryable: false,
            })?;
            report.script = Some(json!({ "ok": true, "channelCount": summary.channel_count }));
            if !meta.manifest.source_url.is_empty() && selected_lives.is_empty() {
                // 订阅地址本身作为直播入口展示
                report.lives.push(json!({ "index": 0, "name": meta.manifest.display_name, "ok": true, "channelCount": summary.channel_count, "groups": summary.groups }));
            }
        }
        _ => {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "不支持探测该来源格式".into(),
                retryable: false,
            });
        }
    }
    Ok((report, proxy, false))
}

fn probe(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let stage_id = value.get("stagingId").and_then(Value::as_str).unwrap_or("");
    let (meta, package) = store::read_stage(&data_dir, stage_id)?;
    let source_bytes = stage_source_bytes(&meta, &package, key)?;
    let (report, _proxy, _) = probe_payload(&data_dir, &meta, &source_bytes, value, key)?;
    Ok(json!({
        "ok": true,
        "sites": report.sites,
        "lives": report.lives,
        "script": report.script,
    }))
}

fn confirm(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let stage_id = value.get("stagingId").and_then(Value::as_str).unwrap_or("");
    let (meta, package) = store::read_stage(&data_dir, stage_id)?;
    let source_bytes = stage_source_bytes(&meta, &package, key)?;
    let mut manifest = meta.manifest.clone();
    if manifest.format == "dvplayer" && !format::can_confirm(&manifest) {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "自定义源协议版本或必需能力不受支持，仅可预览".into(),
            retryable: false,
        });
    }
    let settings_map = value.get("settings").and_then(Value::as_object).cloned().unwrap_or_default();
    let settings = format::validate_settings(&manifest.settings_fields, &settings_map)?;
    let allow_http_confirmed = value.get("allowHttpConfirmed").and_then(Value::as_bool).unwrap_or(false)
        && manifest.permissions.http;
    let name = value
        .get("name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.chars().take(160).collect::<String>())
        .unwrap_or_else(|| manifest.display_name.clone());
    manifest.display_name = name.clone();
    let source_id = value
        .get("sourceId")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.chars().take(96).collect::<String>())
        .unwrap_or_else(|| format!("cs-{}", random_hex(8)));
    if source_id.contains(':') {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "源 ID 不能包含冒号".into(),
            retryable: false,
        });
    }
    let proxy = value.get("proxy").and_then(Value::as_str).unwrap_or("").to_string();

    // 设置里明确填写的新站点地址同样需要进入授权域名（用户此刻正在确认）。
    let mut extra_hosts = Vec::new();
    for field in &manifest.settings_fields {
        if field.kind == "url" {
            if let Some(text) = settings.get(&field.key).and_then(Value::as_str) {
                if let Some(host) = net::host_of(text) {
                    extra_hosts.push(host);
                }
            }
        }
    }

    if manifest.format == "playlist" {
        if manifest.source_url.is_empty() {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "本地直播清单已识别；请通过 IPTV 页面添加文件，本入口只导入在线直播订阅".into(),
                retryable: false,
            });
        }
        let live = TvBoxLiveSummary {
            name: name.clone(),
            live_type: 0,
            url: manifest.source_url.clone(),
            ua: manifest.user_agent.clone(),
            referer: String::new(),
            status: "validate".into(),
            reason: String::new(),
            http: manifest.source_url.to_ascii_lowercase().starts_with("http://"),
        };
        let policy = new_policy(
            net::host_of(&live.url).into_iter().collect::<Vec<String>>(),
            allow_http_confirmed || manifest.permissions.http,
            proxy.clone(),
        );
        let cancel = CancelToken::new();
        let deadline = Instant::now() + Duration::from_secs(12);
        let count = tvbox::validate_live(&policy, &live, &cancel, deadline)
            .map_err(|error| MediaError::Custom {
                code: "INVALID_PLAYLIST".into(),
                message: error,
                retryable: false,
            })?;
        let live_import = import_lives_to_iptv(&data_dir, &live)?;
        store::delete_stage(&data_dir, stage_id);
        return Ok(json!({
            "sourceConfig": Value::Null,
            "liveImport": live_import,
            "liveResult": { "index": 0, "name": name, "ok": true, "channelCount": count.0, "groups": count.1 },
            "manifest": store::public_manifest(&manifest),
        }));
    }

    let mut results_sites = Vec::new();
    let mut results_lives = Vec::new();
    let mut live_import = Value::Null;
    let mut enabled_sites = Vec::new();
    let mut enabled_lives = Vec::new();
    let mut require_source = true;

    if manifest.format == "tvbox" {
        let mut probe_value = value.clone();
        if probe_value.get("selectedSites").is_none() {
            probe_value["selectedSites"] = json!([]);
        }
        if probe_value.get("selectedLives").is_none() {
            probe_value["selectedLives"] = json!([]);
        }
        let (report, _proxy, _allow) = probe_payload(&data_dir, &meta, &source_bytes, &probe_value, key)?;
        results_sites = report.sites;
        results_lives = report.lives;
        let summary = manifest.tvbox.as_ref().ok_or_else(|| MediaError::Custom {
            code: "INVALID_CONFIG".into(),
            message: "TVBox 配置快照缺失".into(),
            retryable: false,
        })?;
        for result in &results_sites {
            if result.get("ok").and_then(Value::as_bool) == Some(true) {
                if let Some(key) = result.get("key").and_then(Value::as_str) {
                    enabled_sites.push(key.to_string());
                }
            }
        }
        // 直播：校验通过后交给现有 IPTV 存储；频道清单才加入，单条 HLS 不算成功。
        let selected_lives: Vec<usize> = value
            .get("selectedLives")
            .and_then(Value::as_array)
            .map(|list| list.iter().filter_map(|v| v.as_u64().map(|n| n as usize)).collect())
            .unwrap_or_default();
        let mut live_entries = Vec::new();
        for result in &results_lives {
            if result.get("ok").and_then(Value::as_bool) == Some(true) {
                if let Some(index) = result.get("index").and_then(Value::as_u64).map(|n| n as usize) {
                    if let Some(live) = summary.lives.get(index) {
                        enabled_lives.push(index);
                        if selected_lives.iter().any(|i| *i == index) {
                            live_entries.push(live.clone());
                        }
                    }
                }
            }
        }
        if !live_entries.is_empty() {
            live_import = import_lives_to_iptv_many(&data_dir, &live_entries);
            manifest.live_source_urls = live_entries.iter().map(|l| l.url.clone()).collect();
        }
        if enabled_sites.is_empty() {
            if !enabled_lives.is_empty() && live_import != Value::Null {
                store::delete_stage(&data_dir, stage_id);
                return Ok(json!({
                    "sourceConfig": Value::Null,
                    "liveImport": live_import,
                    "results": { "sites": results_sites, "lives": results_lives },
                    "manifest": store::public_manifest(&manifest),
                }));
            }
            let failed = results_sites
                .iter()
                .filter_map(|r| r.get("error").and_then(Value::as_str))
                .next()
                .unwrap_or("所选站点均不受支持或未通过探测");
            return Err(MediaError::Custom {
                code: "NO_SUPPORTED_SITE".into(),
                message: format!("没有可用的站点：{failed}"),
                retryable: false,
            });
        }
        // 最终域名授权收缩到实际启用的站点 / 直播 / 设置地址（加订阅原址供刷新）。
        let mut hosts = std::collections::BTreeSet::new();
        for site in summary.sites.iter().filter(|s| enabled_sites.iter().any(|k| k == &s.key)) {
            if let Some(host) = net::host_of(&site.api) {
                hosts.insert(host);
            }
        }
        for live in summary.lives.iter().filter(|l| enabled_lives.iter().any(|i| manifest.tvbox.as_ref().is_some() && l.url == summary.lives[*i].url)) {
            if let Some(host) = net::host_of(&live.url) {
                hosts.insert(host);
            }
        }
        for host in &extra_hosts {
            hosts.insert(host.clone());
        }
        if !manifest.source_url.is_empty() {
            if let Some(host) = net::host_of(&manifest.source_url) {
                hosts.insert(host);
            }
        }
        manifest.allowed_hosts = hosts.iter().cloned().collect();
        manifest.permissions.domains = hosts.into_iter().collect();
        require_source = true;
    } else {
        for field in manifest.settings_fields.iter() {
            if field.kind == "url" {
                if let Some(text) = settings.get(&field.key).and_then(Value::as_str) {
                    if let Some(host) = net::host_of(text) {
                        if !manifest.allowed_hosts.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
                            manifest.allowed_hosts.push(host.clone());
                        }
                        if !manifest.permissions.domains.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
                            manifest.permissions.domains.push(host);
                        }
                    }
                }
            }
        }
        manifest.allowed_hosts.sort();
        manifest.permissions.domains.sort();
    }

    if !require_source {
        store::delete_stage(&data_dir, stage_id);
        return Ok(json!({ "sourceConfig": Value::Null, "liveImport": live_import }));
    }

    let asset_id = new_asset_id();
    manifest.asset_id = asset_id.clone();
    manifest.previous_fingerprint = None;
    store::replace_asset(&data_dir, &asset_id, &manifest, &package)?;
    if manifest.encrypted {
        if let Some(key_text) = key {
            crate::custom::source::register_unlocked_key(&asset_id, key_text.as_str());
        }
    }

    let mut state = InstanceState::default();
    state.settings = settings;
    state.allow_http_confirmed = allow_http_confirmed;
    state.enabled_sites = enabled_sites.clone();
    state.enabled_lives = enabled_lives.clone();
    state.default_site = state.enabled_sites.first().cloned();
    state.last_accessed_ms = store::now_ms();
    if let Err(err) = store::save_state(&data_dir, &source_id, &state) {
        let _ = store::remove_asset(&data_dir, &asset_id);
        return Err(err);
    }
    store::bind_instance_asset(&data_dir, &source_id, &asset_id)?;
    store::delete_stage(&data_dir, stage_id);
    Ok(json!({
        "assetId": asset_id,
        "sourceConfig": {
            "id": source_id,
            "name": name,
            "kind": "custom",
            "base": asset_id,
            "dataDir": data_dir,
        },
        "manifest": store::public_manifest(&manifest),
        "results": { "sites": results_sites, "lives": results_lives },
        "liveImport": live_import,
        "enabledSites": enabled_sites,
        "enabledLives": enabled_lives,
    }))
}

fn random_hex(n: usize) -> String {
    let mut bytes = vec![0u8; n];
    if getrandom::fill(&mut bytes).is_err() {
        return format!("{:016x}", store::now_ms());
    }
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn new_asset_id() -> String {
    format!("cs-{}", random_hex(8))
}

fn unlock(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let asset_id = value.get("assetId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if asset_id.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少资产 ID".into(),
            retryable: false,
        });
    }
    let manifest = store::read_manifest(&data_dir, &asset_id)?;
    if !manifest.encrypted {
        return Ok(json!({ "unlocked": true, "manifest": store::public_manifest(&manifest) }));
    }
    let package = store::read_package(&data_dir, &asset_id)?;
    let builtin = if key.is_none() { crypto::builtin_key_text() } else { None };
    let key_text = key.or(builtin.as_ref()).ok_or_else(|| MediaError::Custom {
        code: "KEY_REQUIRED".into(),
        message: "无法打开加密源文件".into(),
        retryable: false,
    })?;
    let parsed = crypto::parse_key(key_text)?;
    let opened = crypto::open_container(&package, &parsed)?;
    if store::sha256_hex(&opened.bytes) != manifest.fingerprint {
        return Err(MediaError::Custom {
            code: "DECRYPT_FAILED".into(),
            message: "源文件内容不正确或已被篡改".into(),
            retryable: false,
        });
    }
    crate::custom::source::register_unlocked_key(&asset_id, key_text);
    Ok(json!({
        "unlocked": true,
        "manifest": store::public_manifest(&manifest),
    }))
}

fn lock(value: &Value) -> Result<Value> {
    let asset_id = value.get("assetId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if !asset_id.is_empty() {
        crate::custom::source::forget_unlocked_key(&asset_id);
    }
    Ok(json!({ "locked": true }))
}

fn instance_info(value: &Value) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let instance_id = value.get("instanceId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if instance_id.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少实例 ID".into(),
            retryable: false,
        });
    }
    let asset_id = value
        .get("assetId")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| store::instance_asset_id(&data_dir, &instance_id))
        .ok_or_else(|| MediaError::Custom {
            code: "NOT_FOUND".into(),
            message: "实例没有关联的导入资产".into(),
            retryable: false,
        })?;
    let manifest = store::read_manifest(&data_dir, &asset_id)?;
    let state = store::load_state(&data_dir, &instance_id)?;
    let settings = store::settings_json(&state, &manifest.settings_fields);
    let mut out = json!({
        "assetId": asset_id,
        "instanceId": instance_id,
        "manifest": store::public_manifest(&manifest),
        "settings": settings,
        "allowHttpConfirmed": state.allow_http_confirmed,
        "enabledSites": state.enabled_sites,
        "enabledLives": state.enabled_lives,
        "defaultSite": state.default_site,
        "hiddenSites": state.hidden_sites,
    });
    if let Some(summary) = manifest.tvbox.as_ref() {
        out["tvbox"] = json!({
            "sites": summary.sites.iter().map(|site| json!({
                "key": site.key,
                "name": site.name,
                "type": site.site_type,
                "status": site.status,
                "reason": site.reason,
                "searchable": site.searchable,
                "quickSearch": site.quick_search,
                "filterable": site.filterable,
                "http": site.http,
            })).collect::<Vec<_>>(),
            "lives": summary.lives.iter().enumerate().map(|(index, live)| json!({
                "index": index,
                "name": live.name,
                "type": live.live_type,
                "status": live.status,
                "reason": live.reason,
                "http": live.http,
                "urlHost": net::host_of(&live.url).unwrap_or_default(),
                "hasUa": !live.ua.is_empty(),
            })).collect::<Vec<_>>(),
            "warehouses": summary.warehouses.iter().enumerate().map(|(index, warehouse)| json!({
                "index": index,
                "name": warehouse.name,
                "host": warehouse.host,
            })).collect::<Vec<_>>(),
        });
    }
    Ok(out)
}

fn update_settings(value: &Value) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let asset_id = value.get("assetId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    let instance_id = value.get("instanceId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if asset_id.is_empty() || instance_id.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少资产或实例 ID".into(),
            retryable: false,
        });
    }
    let mut manifest = store::read_manifest(&data_dir, &asset_id)?;
    let mut state = store::load_state(&data_dir, &instance_id)?;
    let provided = value.get("settings").and_then(Value::as_object).cloned().unwrap_or_default();
    let settings = format::validate_settings(&manifest.settings_fields, &provided)?;
    let mut new_hosts = Vec::new();
    for field in &manifest.settings_fields {
        if field.kind == "url" {
            if let Some(text) = settings.get(&field.key).and_then(Value::as_str) {
                if let Some(host) = net::host_of(text) {
                    if !manifest.allowed_hosts.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
                        new_hosts.push(host);
                    }
                }
            }
        }
    }
    if !new_hosts.is_empty() && value.get("confirmHosts").and_then(Value::as_bool) != Some(true) {
        return Err(MediaError::Custom {
            code: "CONFIRM_REQUIRED".into(),
            message: format!("站点地址改变，需要重新确认授权域名：{}", new_hosts.join("、")),
            retryable: false,
        });
    }
    for host in new_hosts {
        manifest.allowed_hosts.push(host.clone());
        manifest.permissions.domains.push(host);
    }
    manifest.allowed_hosts.sort();
    manifest.allowed_hosts.dedup();
    manifest.permissions.domains.sort();
    manifest.permissions.domains.dedup();
    write_manifest_checked(&data_dir, &manifest)?;
    state.settings = settings;
    if let Some(flag) = value.get("allowHttpConfirmed").and_then(Value::as_bool) {
        state.allow_http_confirmed = flag && manifest.permissions.http;
    }
    if let Some(sites) = value.get("enabledSites").and_then(Value::as_array) {
        if let Some(summary) = manifest.tvbox.as_ref() {
            let mut enabled = Vec::new();
            for item in sites {
                if let Some(key) = item.as_str() {
                    if summary.sites.iter().any(|s| s.key == key && s.status == "supported") {
                        enabled.push(key.to_string());
                    }
                }
            }
            state.enabled_sites = enabled;
            if state.default_site.as_ref().is_some_and(|d| !state.enabled_sites.contains(d)) {
                state.default_site = state.enabled_sites.first().cloned();
            }
        }
    }
    if let Some(site) = value.get("defaultSite").and_then(Value::as_str) {
        if state.enabled_sites.iter().any(|s| s == site) {
            state.default_site = Some(site.to_string());
        }
    }
    if let Some(hidden) = value.get("hiddenSites").and_then(Value::as_array) {
        state.hidden_sites = hidden.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect();
    }
    state.dirty = true;
    store::save_state(&data_dir, &instance_id, &state)?;
    Ok(json!({ "ok": true, "manifest": store::public_manifest(&manifest) }))
}

fn write_manifest_checked(data_dir: &str, manifest: &AssetManifest) -> Result<()> {
    if !store::has_asset(data_dir, &manifest.asset_id) {
        let package = store::read_package(data_dir, &manifest.asset_id)?;
        if store::sha256_hex(&package) != manifest.fingerprint && !manifest.encrypted {
            return Err(MediaError::Custom {
                code: "CORRUPT_PACKAGE".into(),
                message: "资产内容与指纹不一致".into(),
                retryable: false,
            });
        }
    }
    store::write_manifest(data_dir, manifest)
}

fn allow_host(value: &Value) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let asset_id = value.get("assetId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    let host = value.get("host").and_then(Value::as_str).unwrap_or("").trim().to_ascii_lowercase();
    if asset_id.is_empty() || host.is_empty() || host.len() > 255 {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少资产 ID 或域名".into(),
            retryable: false,
        });
    }
    if net::normalize_host(&host) != host {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "域名格式无效".into(),
            retryable: false,
        });
    }
    let mut manifest = store::read_manifest(&data_dir, &asset_id)?;
    if !manifest.allowed_hosts.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
        manifest.allowed_hosts.push(host.clone());
        manifest.allowed_hosts.sort();
    }
    if !manifest.permissions.domains.iter().any(|h| h.eq_ignore_ascii_case(&host)) {
        manifest.permissions.domains.push(host.clone());
        manifest.permissions.domains.sort();
    }
    write_manifest_checked(&data_dir, &manifest)?;
    Ok(json!({ "ok": true, "host": host, "manifest": store::public_manifest(&manifest) }))
}

fn refresh(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let asset_id = value.get("assetId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if asset_id.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少资产 ID".into(),
            retryable: false,
        });
    }
    let old_manifest = store::read_manifest(&data_dir, &asset_id)?;
    if old_manifest.source_url.trim().is_empty() {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "本地导入的自定义源没有在线订阅地址".into(),
            retryable: false,
        });
    }
    let allow_http = value.get("allowHttp").and_then(Value::as_bool).unwrap_or(old_manifest.permissions.http);
    let user_agent = value
        .get("userAgent")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_string())
        .filter(|s| s.len() <= 512)
        .unwrap_or_else(|| old_manifest.user_agent.clone());
    let request_id = value.get("requestId").and_then(Value::as_str);
    let proxy = value.get("proxy").and_then(Value::as_str).unwrap_or("").to_string();
    let response = fetch_subscription(
        &old_manifest.source_url,
        allow_http,
        &user_agent,
        old_manifest.etag.as_deref(),
        old_manifest.last_modified.as_deref(),
        &proxy,
        request_id,
    )?;
    if response.status == 304 {
        let mut updated = old_manifest.clone();
        updated.fetched_at_ms = store::now_ms();
        let _ = store::write_manifest(&data_dir, &updated);
        return Ok(json!({
            "upToDate": true,
            "updated": false,
            "requiresConfirmation": false,
            "manifest": store::public_manifest(&updated),
        }));
    }
    let response_type = format::response_type_hint(&response.body);
    let outcome = format::analyze_input(
        &old_manifest.display_name,
        &response.body,
        key,
        allow_http,
        user_agent.clone(),
        Some(old_manifest.source_url.clone()),
        response.headers.get("etag").cloned(),
        response.headers.get("last-modified").cloned(),
        Some(response.url.as_str()),
    )?;
    let Outcome::Ready(analysis) = outcome else {
        return Err(MediaError::Custom {
            code: "KEY_REQUIRED".into(),
            message: "无法打开订阅内容".into(),
            retryable: false,
        });
    };
    let mut new_manifest = analysis.manifest;
    new_manifest.asset_id = old_manifest.asset_id.clone();
    new_manifest.display_name = old_manifest.display_name.clone();
    if new_manifest.format == "dvplayer" && !format::can_confirm(&new_manifest) {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "新版本协议或必需能力不受支持，已保留原源".into(),
            retryable: false,
        });
    }
    let changes = diff_manifests(&old_manifest, &new_manifest);
    let confirm_changes = value.get("confirmChanges").and_then(Value::as_bool).unwrap_or(false);
    if !changes.is_empty() && !confirm_changes {
        return Ok(json!({
            "upToDate": false,
            "updated": false,
            "requiresConfirmation": true,
            "changes": changes,
            "newFingerprint": new_manifest.fingerprint,
            "newPermissions": new_manifest.permissions,
            "responseType": response_type,
            "manifest": store::public_manifest(&old_manifest),
        }));
    }
    // 已启用站点消失时提示，不自动换源。
    let confirm_removed = value.get("confirmRemovedSites").and_then(Value::as_bool).unwrap_or(false);
    if let Some(new_tvbox) = new_manifest.tvbox.as_ref() {
        let mut removed = Vec::new();
        let dir = store::instances_dir(&data_dir);
        if let Ok(entries) = std::fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                let asset_binding = std::fs::read_to_string(path.join("asset.txt")).unwrap_or_default();
                if asset_binding.trim() != asset_id {
                    continue;
                }
                if let Ok(bytes) = std::fs::read(path.join("state.json")) {
                    if let Ok(state) = serde_json::from_slice::<InstanceState>(&bytes) {
                        for key in &state.enabled_sites {
                            if !new_tvbox.sites.iter().any(|s| &s.key == key && s.status == "supported") {
                                removed.push(key.clone());
                            }
                        }
                    }
                }
            }
        }
        removed.sort();
        removed.dedup();
        if !removed.is_empty() && !confirm_removed {
            return Ok(json!({
                "upToDate": false,
                "updated": false,
                "requiresConfirmation": true,
                "changes": changes,
                "removedSites": removed,
                "newFingerprint": new_manifest.fingerprint,
                "manifest": store::public_manifest(&old_manifest),
            }));
        }
        // 更新实例：移除消失的站点，不添加新站点；默认站点若消失则清空。
        let dir = store::instances_dir(&data_dir);
        if let Ok(entries) = std::fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                let asset_binding = std::fs::read_to_string(path.join("asset.txt")).unwrap_or_default();
                if asset_binding.trim() != asset_id {
                    continue;
                }
                let Some(instance_id) = path.file_name().and_then(|n| n.to_str()) else { continue };
                // 目录名是 safe_name(instanceId)：对普通 id 同名；哈希名无法反推，
                // 此时从 state.json 里没有 id 字段，跳过（极少数非 ASCII id）。
                if let Ok(mut state) = store::load_state(&data_dir, instance_id) {
                    state.enabled_sites.retain(|key| new_tvbox.sites.iter().any(|s| &s.key == key && s.status == "supported"));
                    if state.default_site.as_ref().is_some_and(|d| !state.enabled_sites.contains(d)) {
                        state.default_site = None;
                    }
                    state.dirty = true;
                    let _ = store::save_state(&data_dir, instance_id, &state);
                }
            }
        }
    }
    new_manifest.previous_fingerprint = Some(old_manifest.fingerprint.clone());
    // 新包与 manifest 一起切换；失败时保留完整的旧目录。
    store::replace_asset(&data_dir, &asset_id, &new_manifest, &analysis.package)?;
    Ok(json!({
        "upToDate": false,
        "updated": true,
        "requiresConfirmation": false,
        "changes": changes,
        "manifest": store::public_manifest(&new_manifest),
        "responseType": response_type,
    }))
}

fn diff_manifests(old: &AssetManifest, new: &AssetManifest) -> Vec<String> {
    let mut changes = Vec::new();
    if old.fingerprint != new.fingerprint {
        changes.push("脚本/配置内容已变化".to_string());
    }
    if old.display_name != new.display_name || old.version != new.version {
        changes.push("名称或版本已变化".to_string());
    }
    if old.format != new.format || old.definition_id != new.definition_id {
        changes.push("来源标识或格式已变化，请确认是否要替换原源".into());
    }
    if old.author != new.author {
        changes.push("来源声明的发布者已变化，无法据此验证作者身份".into());
    }
    if (old.schema, old.revision) != (new.schema, new.revision) {
        changes.push(format!("协议版本已变化：{}.{} → {}.{}", old.schema, old.revision, new.schema, new.revision));
    }
    for (label, previous, current) in [
        ("域名", &old.permissions.domains, &new.permissions.domains),
        ("媒体域名", &old.permissions.media_domains, &new.permissions.media_domains),
        ("图片域名", &old.permissions.image_domains, &new.permissions.image_domains),
    ] {
        for domain in current {
            if !previous.iter().any(|d| d.eq_ignore_ascii_case(domain)) {
                changes.push(format!("新增{label}权限：{domain}"));
            }
        }
    }
    for cap in &new.permissions.capabilities {
        if !old.permissions.capabilities.contains(cap) {
            changes.push(format!("新增能力声明：{cap}"));
        }
    }
    for cap in &new.permissions.optional_capabilities {
        if !old.permissions.optional_capabilities.contains(cap) {
            changes.push(format!("新增可选能力：{cap}"));
        }
    }
    if !old.permissions.http && new.permissions.http {
        changes.push("新增明文 HTTP 声明".to_string());
    }
    if old.trust != new.trust || old.signature_present != new.signature_present {
        changes.push("签名/信任状态已变化".to_string());
    }
    if old.encrypted != new.encrypted || old.container_version != new.container_version {
        changes.push("加密状态或封装版本已变化".to_string());
    }
    if let (Some(old_tv), Some(new_tv)) = (&old.tvbox, &new.tvbox) {
        let old_keys: std::collections::BTreeSet<&str> = old_tv.sites.iter().map(|s| s.key.as_str()).collect();
        let new_keys: std::collections::BTreeSet<&str> = new_tv.sites.iter().map(|s| s.key.as_str()).collect();
        if old_keys != new_keys {
            changes.push("订阅站点列表已变化".to_string());
        }
    }
    changes
}

fn update_asset(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let asset_id = value.get("assetId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    let stage_id = value.get("stagingId").and_then(Value::as_str).unwrap_or("");
    if asset_id.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少资产 ID".into(),
            retryable: false,
        });
    }
    let old_manifest = store::read_manifest(&data_dir, &asset_id)?;
    let (meta, package) = store::read_stage(&data_dir, stage_id)?;
    let _source_bytes = stage_source_bytes(&meta, &package, key)?;
    let mut new_manifest = meta.manifest.clone();
    new_manifest.asset_id = asset_id.clone();
    new_manifest.display_name = old_manifest.display_name.clone();
    if new_manifest.format == "dvplayer" && !format::can_confirm(&new_manifest) {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "新版本协议或必需能力不受支持，已保留原源".into(),
            retryable: false,
        });
    }
    let changes = diff_manifests(&old_manifest, &new_manifest);
    let confirm_changes = value.get("confirmChanges").and_then(Value::as_bool).unwrap_or(false);
    if !changes.is_empty() && !confirm_changes {
        return Ok(json!({
            "updated": false,
            "requiresConfirmation": true,
            "changes": changes,
            "newFingerprint": new_manifest.fingerprint,
            "newPermissions": new_manifest.permissions,
        }));
    }
    new_manifest.previous_fingerprint = Some(old_manifest.fingerprint.clone());
    store::replace_asset(&data_dir, &asset_id, &new_manifest, &package)?;
    store::delete_stage(&data_dir, stage_id);
    Ok(json!({
        "updated": true,
        "requiresConfirmation": false,
        "changes": changes,
        "manifest": store::public_manifest(&new_manifest),
    }))
}

fn remove_instance(value: &Value) -> Result<Value> {
    let data_dir = data_dir_of(&value)?;
    let instance_id = value.get("instanceId").and_then(Value::as_str).unwrap_or("").trim().to_string();
    if instance_id.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "缺少实例 ID".into(),
            retryable: false,
        });
    }
    let asset_id = value
        .get("assetId")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .or_else(|| store::instance_asset_id(&data_dir, &instance_id));
    // 本进程的脚本线程可能还连着这个实例：DVPlayer 源的 SQLite 缓存就在实例
    // 目录里，Windows 上句柄不关 remove_dir_all 删不掉目录。先关掉引擎与会话。
    crate::custom::source::shutdown_instance(&data_dir, &instance_id);
    // 先登记再删：删除窗口内残留引擎的收尾落盘被抑制（脏数据保留不丢）；
    // 删除失败则撤销登记，实例继续可用。
    store::mark_instance_deleted(&data_dir, &instance_id);
    if let Err(err) = store::delete_instance(&data_dir, &instance_id) {
        store::unmark_instance_deleted(&data_dir, &instance_id);
        return Err(err);
    }
    let mut asset_removed = false;
    if let Some(asset_id) = asset_id {
        if !store::asset_in_use(&data_dir, &asset_id) {
            let _ = store::remove_asset(&data_dir, &asset_id);
            crate::custom::source::forget_unlocked_key(&asset_id);
            asset_removed = true;
        }
    }
    Ok(json!({ "removed": true, "assetRemoved": asset_removed }))
}

fn import_lives_op(value: &Value) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let lives: Vec<TvBoxLiveSummary> = value
        .get("lives")
        .and_then(Value::as_array)
        .map(|list| {
            list.iter()
                .filter_map(|item| serde_json::from_value::<TvBoxLiveSummary>(item.clone()).ok())
                .collect()
        })
        .unwrap_or_default();
    if lives.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_ARGUMENT".into(),
            message: "没有可导入的直播源".into(),
            retryable: false,
        });
    }
    let allow_http = value.get("allowHttp").and_then(Value::as_bool).unwrap_or(false);
    let proxy = value.get("proxy").and_then(Value::as_str).unwrap_or("").to_string();
    let mut validated = Vec::new();
    for live in &lives {
        let policy = new_policy(
            net::host_of(&live.url).into_iter().collect::<Vec<String>>(),
            allow_http,
            proxy.clone(),
        );
        let cancel = CancelToken::new();
        let deadline = Instant::now() + Duration::from_secs(12);
        if let Ok((_, _)) = tvbox::validate_live(&policy, live, &cancel, deadline) {
            validated.push(live.clone());
        }
    }
    if validated.is_empty() {
        return Err(MediaError::Custom {
            code: "INVALID_PLAYLIST".into(),
            message: "所选直播源均未通过清单校验".into(),
            retryable: false,
        });
    }
    Ok(import_lives_to_iptv_many(&data_dir, &validated))
}

fn import_lives_to_iptv(data_dir: &str, live: &TvBoxLiveSummary) -> Result<Value> {
    Ok(import_lives_to_iptv_many(data_dir, std::slice::from_ref(live)))
}

fn import_lives_to_iptv_many(data_dir: &str, lives: &[TvBoxLiveSummary]) -> Value {
    let set_dir_payload = json!({ "dir": data_dir }).to_string();
    let _ = crate::iptv::call("setDir", &set_dir_payload);
    let existing_urls: Vec<String> = crate::iptv::call("list", "")
        .ok()
        .and_then(|value| value.get("subscriptions").and_then(Value::as_array).cloned())
        .map(|list| {
            list.iter()
                .filter_map(|item| item.get("url").and_then(Value::as_str).map(|s| s.to_string()))
                .collect()
        })
        .unwrap_or_default();
    let mut added = Vec::new();
    let mut skipped = Vec::new();
    let mut errors = Vec::new();
    for live in lives {
        if existing_urls.iter().any(|url| url == &live.url) {
            skipped.push(json!({ "name": live.name, "urlHost": net::host_of(&live.url).unwrap_or_default(), "reason": "已存在相同地址的直播订阅" }));
            continue;
        }
        let payload = json!({
            "subscription": {
                "id": "",
                "name": live.name,
                "url": live.url,
                "userAgent": live.ua,
                "referer": live.referer,
                "headers": "",
                "headersForSource": false,
                "autoRefresh": true,
            }
        })
        .to_string();
        match crate::iptv::call("save", &payload) {
            Ok(saved) => {
                added.push(json!({
                    "id": saved.get("id").cloned().unwrap_or(Value::Null),
                    "name": saved.get("name").cloned().unwrap_or(Value::String(live.name.clone())),
                    "urlHost": net::host_of(&live.url).unwrap_or_default(),
                }));
            }
            Err(error) => {
                errors.push(json!({ "name": live.name, "error": error }));
            }
        }
    }
    json!({ "added": added, "skipped": skipped, "errors": errors })
}

fn export_custom_sources(value: &Value) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let mut items = Vec::new();
    let mut skipped = Vec::new();
    let mut seen = std::collections::BTreeSet::new();
    let sources = value.get("sources").and_then(Value::as_array).cloned().unwrap_or_default();
    for source in sources {
        let id = source.get("id").and_then(Value::as_str).map(str::trim).unwrap_or("");
        if id.is_empty() || id.len() > 512 || !seen.insert(id.to_owned()) {
            continue;
        }
        let asset_id = source.get("base").and_then(Value::as_str).map(str::trim).unwrap_or("");
        let name = source.get("name").and_then(Value::as_str).map(str::trim).unwrap_or("");
        if asset_id.is_empty() || !store::has_asset(&data_dir, asset_id) {
            skipped.push(json!({ "id": id, "reason": "本机没有该自定义源的内容包" }));
            continue;
        }
        let manifest = match store::read_manifest(&data_dir, asset_id) {
            Ok(manifest) if manifest.asset_id == asset_id => manifest,
            _ => {
                skipped.push(json!({ "id": id, "reason": "自定义源清单损坏或与资产不匹配" }));
                continue;
            }
        };
        let package = match store::read_package(&data_dir, asset_id) {
            Ok(package) if !package.is_empty() && package.len() <= format::MAX_INPUT_BYTES => package,
            _ => {
                skipped.push(json!({ "id": id, "reason": "自定义源内容包缺失或过大" }));
                continue;
            }
        };
        let state = match store::load_state(&data_dir, id) {
            Ok(state) => state,
            Err(_) => {
                skipped.push(json!({ "id": id, "reason": "自定义源实例状态损坏" }));
                continue;
            }
        };
        let display_name = if name.is_empty() { manifest.display_name.clone() } else { name.to_owned() };
        let manifest_value = serde_json::to_value(&manifest)
            .map_err(|_| MediaError::Other("自定义源清单序列化失败".into()))?;
        let state_value = serde_json::to_value(&state)
            .map_err(|_| MediaError::Other("自定义源状态序列化失败".into()))?;
        items.push(json!({
            "id": id,
            "data": {
                "name": display_name,
                "assetId": asset_id,
                "manifest": manifest_value,
                "packageBase64": base64::engine::general_purpose::STANDARD.encode(&package),
                "state": state_value,
            }
        }));
    }
    Ok(json!({ "items": items, "skipped": skipped }))
}

fn validate_sync_manifest(
    manifest: &AssetManifest,
    package: &[u8],
    key: Option<&Zeroizing<String>>,
) -> Result<AssetManifest> {
    let source_url = (!manifest.source_url.trim().is_empty()).then(|| manifest.source_url.clone());
    let outcome = match format::analyze_input(
        &manifest.display_name,
        package,
        key,
        manifest.permissions.http,
        manifest.user_agent.clone(),
        source_url.clone(),
        manifest.etag.clone(),
        manifest.last_modified.clone(),
        source_url.as_deref(),
    ) {
        Ok(outcome) => outcome,
        Err(err)
            if manifest.encrypted
                && key.is_none()
                && matches!(&err, MediaError::Custom { code, .. } if code == "DECRYPT_FAILED") =>
        {
            return Err(MediaError::Custom {
                code: "KEY_REQUIRED".into(),
                message: "同步内容包需要独立密钥或文件已损坏".into(),
                retryable: false,
            });
        }
        Err(err) => return Err(err),
    };
    let Outcome::Ready(analysis) = outcome else {
        return Err(MediaError::Custom {
            code: "KEY_REQUIRED".into(),
            message: "同步内容包需要密钥才能验证".into(),
            retryable: false,
        });
    };
    let analyzed = analysis.manifest;
    // schema/revision 只属于 DVPlayer 协议；TVBox 和播放清单的旧清单
    // 没有这些字段时，不能把 serde 的 v1 默认值当成包不匹配。
    let protocol_matches = analyzed.format != "dvplayer"
        || (analyzed.schema == manifest.schema && analyzed.revision == manifest.revision);
    if analyzed.fingerprint != manifest.fingerprint
        || analyzed.format != manifest.format
        || !protocol_matches
        || (!manifest.definition_id.is_empty() && analyzed.definition_id != manifest.definition_id)
    {
        return Err(MediaError::Custom {
            code: "INVALID_PACKAGE".into(),
            message: "同步内容包与清单不一致".into(),
            retryable: false,
        });
    }
    if !format::can_confirm(&analyzed) {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "同步内容包的协议或必需能力不受支持".into(),
            retryable: false,
        });
    }
    let mut validated = analyzed;
    validated.asset_id = manifest.asset_id.clone();
    validated.display_name = manifest.display_name.clone();
    validated.source_url = manifest.source_url.clone();
    validated.user_agent = manifest.user_agent.clone();
    validated.etag = manifest.etag.clone();
    validated.last_modified = manifest.last_modified.clone();
    validated.fetched_at_ms = manifest.fetched_at_ms;
    validated.previous_fingerprint = manifest.previous_fingerprint.clone();
    validated.live_source_urls = manifest.live_source_urls.clone();
    restore_sync_confirmed_hosts(&mut validated, manifest);
    Ok(validated)
}

fn restore_sync_confirmed_hosts(validated: &mut AssetManifest, confirmed: &AssetManifest) {
    // customSources 是用户已确认的端到端加密快照。TVBox 确认时会把声明
    // 域名收缩到已启用站点，必须原样恢复，不能用并集重新授权已禁用站点。
    if validated.format == "tvbox"
        && (!confirmed.allowed_hosts.is_empty() || !confirmed.permissions.domains.is_empty())
    {
        validated.allowed_hosts = confirmed.allowed_hosts.clone();
        validated.permissions.domains = confirmed.permissions.domains.clone();
        return;
    }

    // 其它格式的确认流程只会在包声明域名之外追加设置/手动授权域名。
    // 能力、媒体/图片域名和协议字段仍以重新分析包内容的结果为准。
    for host in confirmed.allowed_hosts.iter().chain(confirmed.permissions.domains.iter()) {
        if !validated.allowed_hosts.iter().any(|known| known.eq_ignore_ascii_case(host)) {
            validated.allowed_hosts.push(host.clone());
        }
        if !validated.permissions.domains.iter().any(|known| known.eq_ignore_ascii_case(host)) {
            validated.permissions.domains.push(host.clone());
        }
    }
    validated.allowed_hosts.sort();
    validated.allowed_hosts.dedup();
    validated.permissions.domains.sort();
    validated.permissions.domains.dedup();
}

fn sync_restore_rejected(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_PACKAGE".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn apply_custom_sources(value: &Value, key: Option<&Zeroizing<String>>) -> Result<Value> {
    let data_dir = data_dir_of(value)?;
    let strict = match value.get("strict") {
        None => false,
        Some(Value::Bool(strict)) => *strict,
        Some(_) => {
            return Err(MediaError::Custom {
                code: "INVALID_ARGUMENT".into(),
                message: "同步严格模式参数无效".into(),
                retryable: false,
            })
        }
    };
    let mut active_ids = std::collections::BTreeSet::new();
    let mut instance_paths = BTreeMap::new();
    let mut assets = BTreeMap::new();
    let mut valid = Vec::new();
    let mut skipped = Vec::new();
    let mut key_errors = 0;
    let items = match value.get("items") {
        Some(Value::Array(items)) => items.as_slice(),
        _ if strict => return Err(sync_restore_rejected("自定义源同步数据缺少条目列表")),
        _ => &[],
    };
    for item in items {
        let deleted = item.get("deleted").and_then(Value::as_bool).unwrap_or(false);
        let Some(id) = item.get("id").and_then(Value::as_str).map(str::trim)
            .filter(|id| !id.is_empty() && id.len() <= 512) else {
            if deleted {
                continue;
            }
            if strict {
                return Err(sync_restore_rejected("自定义源同步条目标识无效"));
            }
            continue;
        };
        if strict && instance_paths.insert(store::safe_name(id).to_ascii_lowercase(), id).is_some() {
            return Err(sync_restore_rejected("同步数据中有重复或冲突的自定义源标识"));
        }
        if deleted {
            continue;
        }
        active_ids.insert(id);
        let Some(data) = item.get("data").and_then(Value::as_object) else {
            skipped.push(json!({ "id": id, "reason": "自定义源同步数据缺少字段" }));
            continue;
        };
        let asset_id = data.get("assetId").and_then(Value::as_str).map(str::trim).unwrap_or("");
        let manifest: AssetManifest = match data.get("manifest")
            .map(|value| serde_json::from_value::<AssetManifest>(value.clone()))
            .transpose()
        {
            Ok(Some(manifest)) if !asset_id.is_empty() && manifest.asset_id == asset_id && asset_id.len() <= 512 => manifest,
            _ => {
                skipped.push(json!({ "id": id, "reason": "自定义源同步清单无效" }));
                continue;
            }
        };
        let package_text = data.get("packageBase64").and_then(Value::as_str).unwrap_or("");
        if strict {
            let canonical_manifest = serde_json::to_value(&manifest)
                .map_err(|_| sync_restore_rejected("自定义源清单序列化失败"))?;
            let content = (canonical_manifest, package_text);
            if let Some(previous) = assets.insert(store::safe_name(asset_id).to_ascii_lowercase(), content) {
                if previous != (serde_json::to_value(&manifest).unwrap_or(Value::Null), package_text) {
                    return Err(sync_restore_rejected("同一资产对应了不同的清单或内容包"));
                }
            }
        }
        let package = base64::engine::general_purpose::STANDARD
            .decode(package_text)
            .or_else(|_| base64::engine::general_purpose::URL_SAFE.decode(package_text))
            .unwrap_or_default();
        if package.is_empty() || package.len() > format::MAX_INPUT_BYTES {
            skipped.push(json!({ "id": id, "reason": "自定义源同步内容包无效或过大" }));
            continue;
        }
        let manifest = match validate_sync_manifest(&manifest, &package, key) {
            Ok(manifest) => manifest,
            Err(err) => {
                let code = match &err {
                    MediaError::Custom { code, .. } => code.clone(),
                    MediaError::Provider { code, .. } => code.to_string(),
                    _ => "INVALID_PACKAGE".to_string(),
                };
                if code == "KEY_REQUIRED" {
                    key_errors += 1;
                }
                skipped.push(json!({ "id": id, "code": code, "reason": format!("自定义源同步内容包校验失败（{code}）") }));
                continue;
            }
        };
        let state = match data.get("state") {
            Some(value) if !value.is_null() => match <InstanceState as serde::Deserialize>::deserialize(value) {
                Ok(state) => state,
                Err(_) => {
                    skipped.push(json!({ "id": id, "reason": "自定义源同步实例状态无效" }));
                    continue;
                }
            },
            _ => InstanceState::default(),
        };
        let store_bytes: usize = state.store.iter().map(|(k, v)| k.len() + v.len()).sum();
        if store_bytes > store::MAX_STORE_BYTES {
            skipped.push(json!({ "id": id, "reason": "自定义源同步脚本存储超过大小上限" }));
            continue;
        }
        let incoming_name = data.get("name").and_then(Value::as_str).map(str::trim).unwrap_or("");
        let name = if incoming_name.is_empty() { manifest.display_name.clone() } else { incoming_name.to_owned() };
        valid.push(store::RestoreItem { id, name, manifest, package, state });
    }

    if strict && !skipped.is_empty() {
        if key_errors == skipped.len() {
            return Err(MediaError::Custom {
                code: "KEY_REQUIRED".into(),
                message: "同步包含需要来源包密钥的加密源，无法在本机校验".into(),
                retryable: false,
            });
        }
        return Err(sync_restore_rejected("自定义源同步数据校验失败，已取消本次恢复"));
    }

    let mut removed = Vec::new();
    if let Some(local_ids) = value.get("localIds").and_then(Value::as_array) {
        for local in local_ids {
            let Some(id) = local.as_str().map(str::trim).filter(|id| !id.is_empty()) else { continue };
            if active_ids.contains(id) {
                continue;
            }
            if strict {
                let path = store::safe_name(id).to_ascii_lowercase();
                if instance_paths.insert(path, id).is_some_and(|previous| previous != id) {
                    return Err(sync_restore_rejected("本地与同步来源的存储路径冲突"));
                }
            }
            if active_ids.insert(id) {
                removed.push(id);
            }
        }
    }
    // 只有整个批次提交后，才能发布实例引用和进程内解锁密钥。
    if strict {
        store::restore_batch(&data_dir, &valid, &removed)?;
    }
    let mut sources = Vec::with_capacity(valid.len());
    for item in &valid {
        if !strict && store::restore_batch(&data_dir, std::slice::from_ref(item), &[]).is_err() {
            skipped.push(json!({ "id": item.id, "reason": "自定义源同步写入失败" }));
            continue;
        }
        let asset_id = &item.manifest.asset_id;
        if item.manifest.encrypted {
            if let Some(key_text) = key {
                crate::custom::source::register_unlocked_key(asset_id, key_text.as_str());
            }
        }
        sources.push(json!({
            "id": item.id, "name": item.name, "kind": "custom", "base": asset_id, "dataDir": data_dir,
        }));
    }
    if !strict && !removed.is_empty() {
        if let Err(err) = store::restore_batch(&data_dir, &[], &removed) {
            skipped.push(json!({ "reason": format!("自定义源删除应用失败：{err}") }));
        }
    }
    Ok(json!({ "sources": sources, "removed": removed, "skipped": skipped }))
}

fn diagnostics(_value: &Value) -> Result<Value> {
    Ok(json!({
        "jsMemoryLimit": js::JS_MEMORY_LIMIT,
        "maxScriptBytes": crate::custom::js::MAX_SCRIPT_BYTES,
        "maxInputBytes": crate::custom::format::MAX_INPUT_BYTES,
        "maxResponseBytes": net::MAX_RESPONSE_BYTES,
        "maxRedirects": net::MAX_REDIRECTS,
        "normalTimeoutMs": js::NORMAL_TIMEOUT.as_millis() as u64,
        "playTimeoutMs": js::PLAY_TIMEOUT.as_millis() as u64,
        "proxyTimeoutMs": js::PROBE_TIMEOUT.as_millis() as u64,
        "storeBytes": store::MAX_STORE_BYTES,
        "maxSites": tvbox::MAX_SITES,
        "maxSubscriptionDepth": tvbox::MAX_SUBSCRIPTION_DEPTH,
        "encryptedHeaderBytes": crypto::HEADER_LEN,
        "encryptedKeyBytes": crypto::KEY_LEN,
    }))
}
