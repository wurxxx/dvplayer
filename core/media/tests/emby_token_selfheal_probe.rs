//! Emby/Jellyfin「401 自愈」真机探针（只读，不改任何配置）。
//!
//! 两段式验证：
//!
//! 第一段「服务器行为判定」（裸 HTTP，同 DeviceId 登录两次）：
//!   部分定制服务端对「同 DeviceId 重新登录」会轮换 token
//!   并立即作废旧 token（vanilla Emby 则重发同一 token）。先用裸请求确定
//!   目标服务器属于哪一类——这是后面自愈结论的前提：只有轮换型服务器上
//!   「旧实例请求仍成功」才可能来自客户端自愈，而不是 token 根本没被顶掉。
//!
//! 第二段「客户端自愈验证」（走 core 的 EmbySource / JellyfinSource）：
//!   1. 实例 A 登录（浏览实例），libraries 正常；
//!   2. 同配置实例 B 再登录（同 DeviceId）：轮换型服务器上 A 的 token 作废；
//!   3. A 再发请求：修复前 401 直接上抛；修复后核心内部自动重登一次并重试，
//!      对调用方透明成功。轮换型服务器上这一步成功 = 自愈生效（A 的旧 token
//!      已确定作废，成功只可能来自重登 + 重试）；
//!   4. `stats::refresh_with` 带实例刷新端到端可用，刷新后 A 继续可用。
//!   「复用实例且不再登录」的严格验证（数登录次数）在单测里用 mock 服务器
//!   完成（`stats::tests::refresh_with_instance_reuses_it_without_relogin`）。
//!
//! 凭据纪律：密码 / token 一律不打印；只打印存在性、长度与状态码。
//!
//! 运行：
//!   EMBY_PROBE=1 cargo test --test emby_token_selfheal_probe -- --ignored --nocapture
//! 默认 `cargo test` 不会执行（#[ignore] + env 门控双重保险）。

use dvplayer_media::models::ListQuery;
use dvplayer_media::sources::{create, SourceConfig};
use dvplayer_media::stats;
use std::time::{Duration, Instant};

fn settings_path() -> std::path::PathBuf {
    let home = std::env::var("HOME").expect("HOME");
    std::path::Path::new(&home)
        .join("Library/Application Support/DvPlayer/settings.json")
}

fn load_http_sources() -> Vec<SourceConfig> {
    let text = std::fs::read_to_string(settings_path()).expect("读不到 settings.json");
    let value: serde_json::Value = serde_json::from_str(&text).expect("settings.json 解析失败");
    let mut out = Vec::new();
    for item in value.get("sources").and_then(|s| s.as_array()).into_iter().flatten() {
        let cfg: SourceConfig = serde_json::from_value(item.clone()).expect("源配置解析失败");
        if cfg.kind == "emby" || cfg.kind == "jellyfin" {
            out.push(cfg);
        }
    }
    out
}

fn http_client(proxy: &str) -> reqwest::blocking::Client {
    let builder = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(20))
        .user_agent(format!("DVPlayer/{}", env!("CARGO_PKG_VERSION")));
    if proxy.trim().is_empty() {
        builder.build().unwrap()
    } else {
        builder.proxy(reqwest::Proxy::all(proxy).unwrap()).build().unwrap()
    }
}

/// MediaBrowser 认证头（与 core 的 `client_header` 同构；DeviceId 用配置里的
/// `id`——服务器按它判定「同设备重登」）。token 为 None 时不带 Token 字段。
/// Device / Version 按 core 的同款规则取（测试进程没注入客户端信息时：
/// 平台名 + 核心版本），避免服务器对陌生客户端标识特殊处理。
fn media_browser_header(device_id: &str, token: Option<&str>) -> String {
    let device = if cfg!(target_os = "android") {
        "Android"
    } else if cfg!(target_os = "macos") {
        "macOS"
    } else if cfg!(target_os = "windows") {
        "Windows"
    } else {
        "Linux"
    };
    let mut header = format!(
        "MediaBrowser Client=\"DVPlayer\", Device=\"{device}\", DeviceId=\"{device_id}\", Version=\"{}\"",
        env!("CARGO_PKG_VERSION")
    );
    if let Some(token) = token {
        header.push_str(&format!(", Token=\"{token}\""));
    }
    header
}

/// 裸登录：`POST /Users/AuthenticateByName`，返回 `(AccessToken, UserId)`。
fn raw_login(
    client: &reqwest::blocking::Client,
    cfg: &SourceConfig,
) -> Option<(String, Option<String>)> {
    let url = format!("{}/Users/AuthenticateByName", cfg.base.trim_end_matches('/'));
    let body = serde_json::json!({ "Username": cfg.username, "Pw": cfg.password });
    // 与 EmbySource 的登录请求同构：认证头只带客户端信息、不带 token。
    let anonymous = media_browser_header(&cfg.id, None);
    let resp = client
        .post(&url)
        .header("X-Emby-Authorization", anonymous.clone())
        .header("Authorization", anonymous)
        .header("Content-Type", "application/json")
        .body(body.to_string())
        .send()
        .ok()?;
    let status = resp.status();
    if !status.is_success() {
        println!("  [raw] 登录 HTTP {status}");
        return None;
    }
    let value: serde_json::Value = resp.json().ok()?;
    let token = value.get("AccessToken")?.as_str()?.to_string();
    let user_id = value
        .get("User")
        .and_then(|u| u.get("Id"))
        .and_then(|id| id.as_str())
        .map(str::to_string);
    Some((token, user_id))
}

/// 用给定 token 请求一个受保护端点，返回 HTTP 状态码。
///
/// 头集合与 EmbySource 的 `send_once` 完全一致（三重携带）：某自研服务端
/// 只认 `X-Emby-Token`，少发一个头会把「token 有效」误判成 401。
fn raw_protected_status(
    client: &reqwest::blocking::Client,
    cfg: &SourceConfig,
    token: &str,
    user_id: Option<&str>,
) -> Option<u16> {
    // 优先 /Users/{uid}/Views（某定制服务端对 /Users/Me 定制成 403，不能用）；
    // 拿不到 uid 时退回 /Users/Me，结果按状态码解读。
    let path = match user_id {
        Some(uid) => format!("/Users/{uid}/Views"),
        None => "/Users/Me".to_string(),
    };
    let url = format!("{}{}", cfg.base.trim_end_matches('/'), path);
    let auth = media_browser_header(&cfg.id, Some(token));
    let resp = client
        .get(&url)
        .header("X-Emby-Authorization", auth.clone())
        .header("Authorization", auth)
        .header("X-Emby-Token", token)
        .send()
        .ok()?;
    Some(resp.status().as_u16())
}

/// 服务器是否「同 DeviceId 重登即轮换 token」：
/// `Some(true)` 旧 token 被顶掉（401）；`Some(false)` 旧 token 仍有效；
/// `None` 无法判定（网络 / 登录失败）。
fn raw_rotation_check(cfg: &SourceConfig) -> Option<bool> {
    let client = http_client(&cfg.proxy);
    let (token1, user_id) = raw_login(&client, cfg)?;
    // 先确认 token1 本身可用（排除「账号本身有问题」的干扰）。
    let first = raw_protected_status(&client, cfg, &token1, user_id.as_deref())?;
    if first == 401 {
        println!("  [raw] 第一次登录的 token 立即 401——账号 / 服务器异常，无法判定");
        return None;
    }
    // 同 DeviceId 再登录一次，然后看 token1 是否还活着。
    let (_token2, _user2) = raw_login(&client, cfg)?;
    let second = raw_protected_status(&client, cfg, &token1, user_id.as_deref());
    match second {
        Some(401) => {
            println!("  [raw] 同 DeviceId 重登后旧 token → 401：该服务器轮换 token");
            Some(true)
        }
        Some(status) => {
            println!("  [raw] 同 DeviceId 重登后旧 token → HTTP {status}：未轮换");
            Some(false)
        }
        None => {
            println!("  [raw] 复查请求失败，无法判定");
            None
        }
    }
}

fn probe_one(cfg: &SourceConfig) {
    println!("\n================ 源：{}（{}）================", cfg.name, cfg.base);
    println!(
        "  username 长度={}，password 是否配置={}",
        cfg.username.len(),
        !cfg.password.is_empty()
    );

    // 第一段：服务器行为判定（自愈结论的解释前提）。
    let rotates = raw_rotation_check(cfg);

    // 第二段：客户端自愈验证（走 core 的适配器）。
    let mut a = match create(cfg) {
        Some(s) => s,
        None => {
            println!("  [A] create 失败");
            return;
        }
    };
    let t = Instant::now();
    if let Err(err) = a.login() {
        println!("  [A] login 失败：{err}");
        return;
    }
    println!("  [A] login 成功（{:?}）", t.elapsed());
    match a.libraries() {
        Ok(libs) => println!("  [A] libraries 成功：{} 个库", libs.len()),
        Err(err) => {
            println!("  [A] libraries 失败：{err}");
            return;
        }
    }

    // 同配置实例 B 再登录（同 DeviceId）：轮换型服务器上这会作废旧 token。
    let mut b = match create(cfg) {
        Some(s) => s,
        None => return,
    };
    match b.login() {
        Ok(()) => println!("  [B] 第二个实例 login 成功（新 token，同 DeviceId）"),
        Err(err) => {
            println!("  [B] 第二个实例 login 失败：{err}");
            return;
        }
    }

    // A 的下一个请求：修复前 401 直接上抛；修复后自动重登 + 重试。
    let t = Instant::now();
    let heal_result = a.libraries();
    let elapsed = t.elapsed();
    match &heal_result {
        Ok(libs) => match rotates {
            Some(true) => println!(
                "  [heal] A 再次 libraries 成功（{:?}，{} 个库）——旧 token 已确定作废，\
                 成功只可能来自自动重登 + 重试：自愈生效",
                elapsed,
                libs.len()
            ),
            Some(false) => println!(
                "  [heal] A 再次 libraries 成功（{:?}，{} 个库）——该服务器不轮换 token，\
                 无需自愈（旧 token 未被顶掉）",
                elapsed,
                libs.len()
            ),
            None => println!(
                "  [heal] A 再次 libraries 成功（{:?}，{} 个库）——服务器行为未判定，\
                 无法区分「未轮换」与「已自愈」",
                elapsed,
                libs.len()
            ),
        },
        Err(err) => println!("  [heal] A 再次 libraries 失败：{err}——自愈未生效！"),
    }

    // 统计复用：带 A 实例刷新统计，端到端可用。
    let dir = std::env::temp_dir().join("dvplayer-emby-selfheal-probe");
    let _ = std::fs::create_dir_all(&dir);
    let dir = dir.to_string_lossy().to_string();
    let t = Instant::now();
    match stats::refresh_with(cfg, &dir, 0, Some(&*a)) {
        Ok(counts) => println!(
            "  [stats] refresh_with(带实例) 成功（{:?}）：电影={:?} 剧集={:?}",
            t.elapsed(),
            counts.movies,
            counts.series
        ),
        Err(err) => println!("  [stats] refresh_with(带实例) 失败：{err}"),
    }
    // 统计刷新后 A 应继续可用（复用路径不应再动 token）。
    match a.libraries() {
        Ok(libs) => println!("  [stats] 刷新后 A 的 libraries 仍成功（{} 个库）", libs.len()),
        Err(err) => println!("  [stats] 刷新后 A 的 libraries 失败：{err}"),
    }

    // 顺手验证 items / counts 这些常用路径也正常。
    if let Ok(libs) = a.libraries() {
        if let Some(first) = libs.first() {
            let q = ListQuery {
                kinds: Vec::new(),
                genre: None,
                sort: None,
                descending: false,
                recursive: false,
                filters: Default::default(),
                cursor: None,
            };
            match a.items(&first.id, 1, 5, &q) {
                Ok(page) => println!(
                    "  [chain] items({}) 成功：本页 {} 条 / 共 {} 条",
                    first.title,
                    page.items.len(),
                    page.total
                ),
                Err(err) => println!("  [chain] items({}) 失败：{err}", first.title),
            }
        }
    }
    match a.counts() {
        Ok(c) => println!("  [chain] counts 成功：电影={:?} 剧集={:?}", c.movies, c.series),
        Err(err) => println!("  [chain] counts 失败：{err}"),
    }
}

#[test]
#[ignore]
fn probe_emby_token_selfheal() {
    if std::env::var("EMBY_PROBE").is_err() {
        eprintln!("跳过：未设置 EMBY_PROBE=1");
        return;
    }
    let sources = load_http_sources();
    println!(
        "settings.json 里 kind=emby/jellyfin 的源共 {} 个",
        sources.len()
    );
    for cfg in &sources {
        probe_one(cfg);
    }
}