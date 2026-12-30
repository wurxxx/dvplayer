//! 自建库是设备上的索引，不是新的网盘账号。只有 page 和用户提交的扫描会列目录。
mod metadata;
mod pages;
pub(crate) mod presentation;
mod profile;
mod scan;
mod scraping;
mod sidecar;
mod store;
#[cfg(test)]
mod perf;
#[cfg(test)]
mod tests;

use crate::cloud::source::{catalog_account, catalog_page};
use crate::sources::SourceConfig;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::path::Path;
use std::time::Duration;

type Res<T> = Result<T, String>;

#[cfg(test)]
pub(crate) fn init_schema_for_test(db: &Connection) -> Res<()> {
    store::init(db)
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Node {
    pub source: String,
    pub raw: String,
    pub name: String,
    pub kind: String,
    pub item_id: String,
    pub size: u64,
    pub modified: i64,
    #[serde(default)]
    pub thumb: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub(crate) struct Page {
    pub nodes: Vec<Node>,
    pub next: Option<u64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Request {
    dir: String,
    sources: Vec<SourceConfig>,
    query: Value,
    #[serde(default)]
    tmdb_key: String,
    #[serde(default)]
    proxy: String,
    #[serde(default)]
    prefs: Value,
}

fn sql_error(error: rusqlite::Error) -> String {
    format!("无法读写本地媒体库：{error}")
}

/// 供同步适配器在全新设备上首次应用网盘媒体库快照时初始化本地数据库。
pub(crate) fn ensure_sync_database(dir: &Path) -> Res<()> {
    let Some(dir_str) = dir.to_str() else {
        return Err("媒体库数据目录无效".into());
    };
    open(dir_str).map(|_| ())
}

fn open(dir: &str) -> Res<Connection> {
    if !Path::new(dir).is_absolute() {
        return Err("媒体库数据目录无效".into());
    }
    std::fs::create_dir_all(dir).map_err(|e| format!("无法建立媒体库数据目录：{e}"))?;
    let path = Path::new(dir).join("cloud-library.sqlite3");
    let existed = path.is_file();
    let db = Connection::open(&path).map_err(sql_error)?;
    db.busy_timeout(Duration::from_secs(3)).map_err(sql_error)?;
    const CURRENT_VERSION: i32 = 2;
    let version: i32 = db.query_row("PRAGMA user_version", [], |r| r.get(0)).map_err(sql_error)?;
    if version > CURRENT_VERSION {
        return Err("媒体库来自更新版本，请升级 DVPlayer 后再打开".into());
    }
    if version < CURRENT_VERSION && existed {
        let backup = path.with_extension(format!("v{version}.sqlite3"));
        if !backup.exists() {
            let temp = tempfile_path(&path);
            db.execute("VACUUM INTO ?", [temp.to_string_lossy().as_ref()]).map_err(sql_error)?;
            std::fs::rename(&temp, &backup).or_else(|e| {
                if backup.exists() { std::fs::remove_file(&temp) } else { Err(e) }
            }).map_err(|e| format!("无法保存媒体库升级备份：{e}"))?;
        }
    }
    if version == CURRENT_VERSION {
        db.execute_batch("PRAGMA foreign_keys=ON").map_err(sql_error)?;
        return Ok(db);
    }
    db.execute_batch(
        "PRAGMA foreign_keys=ON; BEGIN IMMEDIATE;
        CREATE TABLE IF NOT EXISTS catalog_account(source TEXT PRIMARY KEY, owner TEXT NOT NULL);",
    )
    .map_err(sql_error)?;
    store::init(&db)?;
    if version < 2 {
        let has_column = |name: &str| -> Res<bool> {
            db.query_row(
                "SELECT EXISTS(SELECT 1 FROM pragma_table_info('catalog_meta') WHERE name=?)",
                [name],
                |r| r.get(0),
            )
            .map_err(sql_error)
        };
        if !has_column("identity_state")? {
            db.execute_batch(
                "ALTER TABLE catalog_meta ADD COLUMN identity_state TEXT NOT NULL DEFAULT 'pending';",
            )
            .map_err(sql_error)?;
        }
        if !has_column("artwork_state")? {
            db.execute_batch(
                "ALTER TABLE catalog_meta ADD COLUMN artwork_state TEXT NOT NULL DEFAULT 'pending';",
            )
            .map_err(sql_error)?;
        }
    }
    db.execute_batch("PRAGMA user_version=2; COMMIT").map_err(sql_error)?;
    Ok(db)
}

fn tempfile_path(path: &Path) -> std::path::PathBuf {
    static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let id = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    path.with_extension(format!("{}.{}.tmp", std::process::id(), id))
}

// 单次调用独占连接。只在只读浏览时缩小 root 视图，管理操作仍要求所有根授权。
fn visible_roots(db: &Connection, sources: &[SourceConfig]) -> Res<()> {
    db.execute_batch("CREATE TEMP TABLE allowed(source TEXT PRIMARY KEY);
        CREATE TEMP VIEW root AS SELECT r.* FROM main.root r JOIN allowed USING(source);")
        .map_err(sql_error)?;
    for src in sources {
        if authorize(db, sources, &src.id, false).is_ok() {
            db.execute("INSERT OR IGNORE INTO allowed VALUES(?)", [&src.id]).map_err(sql_error)?;
        }
    }
    Ok(())
}

fn source<'a>(sources: &'a [SourceConfig], id: &str) -> Res<&'a SourceConfig> {
    sources
        .iter()
        .find(|s| s.id == id && matches!(s.kind.as_str(), "p115" | "quark"))
        .ok_or_else(|| "原网盘账号不可用，请重新连接".to_string())
}

// 源配置可能被原地编辑为另一个账号。不能把旧目录 ID 交给新账号解析。
fn authorize(db: &Connection, sources: &[SourceConfig], id: &str, bind: bool) -> Res<()> {
    let config = source(sources, id)?;
    let owner = format!("{}:{}", config.kind, catalog_account(config)?);
    if bind {
        db.execute(
            "INSERT OR IGNORE INTO catalog_account VALUES(?1,?2)",
            params![id, owner],
        )
        .map_err(sql_error)?;
    }
    let valid: bool = db
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM catalog_account WHERE source=?1 AND owner=?2)",
            params![id, owner],
            |r| r.get(0),
        )
        .map_err(sql_error)?;
    if valid {
        Ok(())
    } else {
        Err("网盘账号已更换，请恢复原账号或另建媒体源".into())
    }
}

// 仅限已绑定此设备索引的原账号；登录过期、风控和显式退出不走离线分支。
pub(crate) fn offline_index(config: &SourceConfig) -> bool {
    let path = Path::new(&config.data_dir).join("cloud-library.sqlite3");
    if !path.is_absolute() || !path.is_file() { return false; }
    Connection::open_with_flags(path, rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY)
        .is_ok_and(|db| authorize(&db, std::slice::from_ref(config), &config.id, false).is_ok())
}

fn folder(value: &Value) -> Res<Node> {
    let mut node: Node = serde_json::from_value(value.clone()).map_err(|_| "无效的目录参数")?;
    if node.kind != "folder"
        || node.source.is_empty()
        || node.raw.is_empty()
        || node.name.trim().is_empty()
    {
        return Err("请选择有效的网盘目录".into());
    }
    node.thumb.clear();
    Ok(node)
}

pub(crate) fn call(mut request: Request) -> Res<Value> {
    let q = std::mem::take(&mut request.query);
    let op = q["op"].as_str().ok_or("缺少媒体库操作")?;
    if op == "profile" {
        return profile::profile(&request, &q);
    }
    if op == "testTmdb" {
        return scraping::test_connection(&q);
    }
    if op == "tmdbVideos" {
        return crate::trailers::videos_op(&request.tmdb_key, &request.proxy, &q);
    }
    if op == "doubanTrailers" {
        return crate::trailers::douban_trailers_op(&q);
    }
    if op == "doubanTrailerUrl" {
        return crate::trailers::douban_trailer_url_op(&q);
    }
    if op == "page" {
        let node = folder(&q["node"])?;
        let config = source(&request.sources, &node.source)?;
        return pages::browse(config, &node, &q, &request.dir);
    }
    let mut db = open(&request.dir)?;
    if op == "home" || op == "list" {
        visible_roots(&db, &request.sources)?;
    }
    let check = |v: &Value, bind: bool| -> Res<()> {
        authorize(&db, &request.sources, &folder(v)?.source, bind)
    };
    match op {
        "pin" => check(&q["node"], true)?,
        "create" => {
            for root in q["roots"].as_array().ok_or("请选择来源目录")? {
                check(root, true)?;
            }
        }
        "home" => (),
        "shortcut" => {
            let id = q["id"].as_i64().ok_or("缺少快捷入口编号")?;
            let owner: String = db
                .query_row("SELECT source FROM shortcut WHERE id=?", [id], |r| r.get(0))
                .optional()
                .map_err(sql_error)?
                .ok_or("快捷入口已移除")?;
            authorize(&db, &request.sources, &owner, false)?;
        }
        _ => {
            let id = q["id"].as_i64().ok_or("缺少媒体库编号")?;
            let plan = store::plan(&db, id)?;
            if plan.1.is_empty() && op == "list" {
                return Err("媒体库的来源未连接，请重新登录".into());
            }
            for root in &plan.1 {
                authorize(&db, &request.sources, &root.source, false)?;
            }
            match op {
                "bind" => check(&q["node"], true)?,
                "preferences" | "savePreferences" => {
                    let result = scraping::preferences(&mut db, id, &request, &q)?;
                    if op == "savePreferences" {
                        crate::sync::catalog_sync::mark_dirty(Path::new(&request.dir), "preferences");
                    }
                    return Ok(result);
                }
                "searchTmdb" | "posters" | "applyMatch" | "applyPoster" | "preview" | "readWork" => {
                    let result = scraping::interactive(&mut db, id, &request, &q)?;
                    if matches!(op, "applyMatch" | "applyPoster") {
                        crate::sync::catalog_sync::mark_dirty(Path::new(&request.dir), op);
                    }
                    return Ok(result);
                }
                "scan" | "scrape" => {
                    let mode = if op == "scrape" {
                        Some(scraping::Mode::parse(&q)?)
                    } else {
                        None
                    };
                    return scan::start(
                        request,
                        id,
                        plan,
                        mode,
                        q["initial"] == true,
                        q.get("node")
                            .filter(|v| !v.is_null())
                            .map(folder)
                            .transpose()?,
                        q["resume"] == true,
                        q["restart"] == true,
                    );
                }
                "status" | "cancel" => return scan::status(&request.dir, id, op == "cancel"),
                _ => (),
            }
        }
    }
    let mut result = store::command(&mut db, &q)?;
    if matches!(
        op,
        "pin" | "shortcut" | "create" | "remove" | "bind" | "unbind" | "match" | "unlock"
    ) {
        crate::sync::catalog_sync::mark_dirty(Path::new(&request.dir), op);
    }
    if op == "home" {
        let visible = |node: &Value| {
            node["source"]
                .as_str()
                .is_some_and(|id| authorize(&db, &request.sources, id, false).is_ok())
        };
        if let Some(rows) = result["shortcuts"].as_array_mut() {
            rows.retain(|s| visible(&s["node"]));
        }
        if let Some(rows) = result["libraries"].as_array_mut() {
            rows.retain(|l| {
                l["roots"]
                    .as_array()
                    .is_some_and(|roots| !roots.is_empty() && roots.iter().all(visible))
            });
        }
    }
    Ok(result)
}
