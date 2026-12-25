//! 独立于 InstanceState。已导入实例使用本机 SQLite；预览只使用内存。
use std::path::PathBuf;
use std::time::{Duration, Instant};

use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde_json::{json, Value};

use super::{native_error, now_ms};
use crate::custom::net::CancelToken;
use crate::error::Result;

const MAX_BYTES: i64 = 32 * 1024 * 1024;
const MAX_ENTRIES: i64 = 8192;
const MAX_VALUE: usize = 1024 * 1024;

#[derive(Default)]
pub(super) struct Cache {
    path: Option<PathBuf>,
    db: Option<Connection>,
}

impl Cache {
    pub(super) fn new(path: Option<PathBuf>) -> Self {
        Self { path, db: None }
    }

    fn connection(&mut self) -> rusqlite::Result<&mut Connection> {
        if self.db.is_none() {
            let db = match &self.path {
                Some(path) => {
                    if let Some(parent) = path.parent() {
                        let _ = std::fs::create_dir_all(parent);
                    }
                    let db = Connection::open(path)?;
                    #[cfg(unix)]
                    {
                        use std::os::unix::fs::PermissionsExt;
                        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
                    }
                    let _ = db.execute_batch("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL;");
                    db
                }
                None => Connection::open_in_memory()?,
            };
            db.busy_timeout(Duration::from_millis(100))?;
            db.execute_batch("CREATE TABLE IF NOT EXISTS entries (
                key TEXT PRIMARY KEY, value TEXT NOT NULL, bytes INTEGER NOT NULL,
                expires INTEGER, touched INTEGER NOT NULL);
                CREATE INDEX IF NOT EXISTS expiry ON entries(expires);
                CREATE INDEX IF NOT EXISTS lru ON entries(touched,bytes);")?;
            self.db = Some(db);
        }
        Ok(self.db.as_mut().unwrap())
    }

    pub(super) fn call(&mut self, method: &str, input: &Value, cancel: &CancelToken, deadline: Instant) -> Result<Value> {
        let check = || {
            if cancel.is_cancelled() {
                Err(native_error("CANCELLED", "已取消"))
            } else if Instant::now() >= deadline {
                Err(native_error("TIMEOUT", "缓存操作超时"))
            } else {
                Ok(())
            }
        };
        check()?;
        let key = input["key"].as_str().ok_or_else(|| native_error("INVALID_ARGUMENT", "需要缓存键"))?;
        if key.len() > 1024 || key.contains('\0') || (key.is_empty() && !matches!(method, "cache.clear" | "cache.stats")) {
            return Err(native_error("INVALID_ARGUMENT", "缓存键无效"));
        }
        let now = now_ms() as i64;
        let expires = match input.get("ttlMs") {
            None => None,
            Some(v) => Some(v.as_i64().filter(|n| *n > 0 && *n <= 9_007_199_254_740_991)
                .ok_or_else(|| native_error("INVALID_ARGUMENT", "ttlMs 必须为正整数"))? + now),
        };
        let value = input["value"].as_str();
        if method == "cache.set" && value.is_none_or(|s| s.len() > MAX_VALUE) {
            return Err(native_error("CACHE_LIMIT", "缓存值必须是 1 MiB 以内的字符串"));
        }
        let io = |_: rusqlite::Error| native_error("CACHE_IO", "本机缓存读写失败");
        let tx = self.connection().map_err(io)?.transaction_with_behavior(TransactionBehavior::Immediate).map_err(io)?;
        tx.execute("DELETE FROM entries WHERE expires <= ?", [now]).map_err(io)?;
        let result = match method {
            "cache.get" => {
                let value: Option<String> = tx.query_row(
                    "UPDATE entries SET touched=(SELECT coalesce(max(touched),0)+1 FROM entries) WHERE key=? RETURNING value",
                    [key], |row| row.get(0)).optional().map_err(io)?;
                json!({"value":value})
            }
            "cache.set" => {
                let value = value.unwrap();
                tx.execute("INSERT OR REPLACE INTO entries(key,value,bytes,expires,touched)
                    VALUES (?,?,?,?,(SELECT coalesce(max(touched),0)+1 FROM entries))",
                    params![key, value, key.len()+value.len(), expires]).map_err(io)?;
                let (mut count, mut bytes): (i64, i64) = tx.query_row(
                    "SELECT count(*),sum(bytes) FROM entries", [], |row| Ok((row.get(0)?, row.get(1)?))).map_err(io)?;
                let mut evict = tx.prepare("DELETE FROM entries WHERE rowid=(SELECT rowid FROM entries ORDER BY touched LIMIT 1) RETURNING bytes").map_err(io)?;
                while count > MAX_ENTRIES || bytes > MAX_BYTES {
                    check()?;
                    bytes -= evict.query_row([], |row| row.get::<_, i64>(0)).map_err(io)?;
                    count -= 1;
                }
                Value::Null
            }
            "cache.remove" => {
                tx.execute("DELETE FROM entries WHERE key=?", [key]).map_err(io)?;
                Value::Null
            }
            "cache.clear" => json!(tx.execute("DELETE FROM entries WHERE instr(key,?)=1", [key]).map_err(io)?),
            "cache.stats" => tx.query_row("SELECT count(*),coalesce(sum(bytes),0) FROM entries WHERE instr(key,?)=1",
                [key], |row| Ok(json!({"count":row.get::<_, i64>(0)?, "bytes":row.get::<_, i64>(1)?}))).map_err(io)?,
            _ => return Err(native_error("UNSUPPORTED", "未知缓存操作")),
        };
        check()?;
        tx.commit().map_err(io)?;
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cache_expiry_literal_prefix_and_lru() {
        let mut cache = Cache::default();
        let token = CancelToken::new();
        let deadline = Instant::now() + Duration::from_secs(5);
        let mut call = |method, input: Value| cache.call(method, &input, &token, deadline).unwrap();
        for key in ["a%", "ab", "ac"] {
            call("cache.set", json!({"key":key,"value":"v"}));
        }
        assert_eq!(call("cache.clear", json!({"key":"a%"})), 1);
        assert_eq!(call("cache.stats", json!({"key":"a"})), json!({"count":2,"bytes":6}));
        let db = cache.connection().unwrap();
        db.execute("UPDATE entries SET expires=1 WHERE key='ac'", []).unwrap();
        db.execute("UPDATE entries SET bytes=? WHERE key='ab'", [MAX_BYTES-3]).unwrap();
        let mut call = |method, input: Value| cache.call(method, &input, &token, deadline).unwrap();
        assert!(call("cache.get", json!({"key":"ac"}))["value"].is_null());
        call("cache.set", json!({"key":"ad","value":"x"}));
        assert_eq!(call("cache.get", json!({"key":"ab"}))["value"], "v");
        call("cache.set", json!({"key":"ae","value":"y"}));
        assert!(call("cache.get", json!({"key":"ad"}))["value"].is_null());
        assert_eq!(call("cache.get", json!({"key":"ab"}))["value"], "v");
    }
}
