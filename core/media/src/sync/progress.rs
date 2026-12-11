//! 观看进度文件的同步辅助。
//!
//! 本机源（本地 / strm / 网盘）的进度是 `dataDir` 下的 JSON 文件：
//! - `local-library-progress-<源id>.json`
//! - `cloud-progress-<源id>.json`
//!
//! 同步核心只认识统一分区，这里把文件包装成 `map` 分区（id = 文件名），
//! 平台勾选「观看记录/进度」时提交/应用。服务端回写的进度不在本机文件里，
//! 仍由各源自己同步。
//!
//! 上限：最多 64 个文件、单文件 4 MiB；坏 JSON 不写回。

use std::fs;
use std::path::{Path, PathBuf};

use serde_json::{json, Value};

pub const MAX_FILES: usize = 64;
pub const MAX_FILE_BYTES: u64 = 4 * 1024 * 1024;

const PREFIXES: &[&str] = &["local-library-progress-", "cloud-progress-"];

fn eligible(name: &str) -> bool {
    name.ends_with(".json")
        && !name.ends_with(".tmp")
        && PREFIXES
            .iter()
            .any(|prefix| name.starts_with(prefix))
}

/// 扫描 `data_dir` 里的进度文件，导出成 `map` 分区。
pub fn export(data_dir: &Path) -> Value {
    let mut items = Vec::new();
    let Ok(entries) = fs::read_dir(data_dir) else {
        return json!({"kind": "map", "items": []});
    };
    let mut files: Vec<PathBuf> = entries
        .filter_map(|entry| entry.ok())
        .map(|entry| entry.path())
        .filter(|path| {
            path.file_name()
                .and_then(|name| name.to_str())
                .is_some_and(eligible)
        })
        .filter(|path| {
            fs::metadata(path)
                .map(|meta| meta.is_file() && meta.len() > 0 && meta.len() <= MAX_FILE_BYTES)
                .unwrap_or(false)
        })
        .collect();
    files.sort();
    for path in files.into_iter().take(MAX_FILES) {
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        let Ok(bytes) = fs::read(&path) else { continue };
        let Ok(value) = serde_json::from_slice::<Value>(&bytes) else {
            continue;
        };
        items.push(json!({
            "id": name,
            "data": {"name": name, "json": value},
        }));
    }
    json!({"kind": "map", "items": items})
}

/// 应用同步回来的分区；返回 (写入数, 跳过数)。
pub fn apply(data_dir: &Path, section: &Value) -> (usize, usize) {
    let Some(items) = section.get("items").and_then(Value::as_array) else {
        return (0, 0);
    };
    let mut applied = 0;
    let mut skipped = 0;
    for (index, item) in items.iter().enumerate() {
        if index >= MAX_FILES {
            skipped += 1;
            continue;
        }
        if item.get("deleted").and_then(Value::as_bool).unwrap_or(false) {
            continue;
        }
        let Some(name) = item
            .get("data")
            .and_then(|data| data.get("name"))
            .and_then(Value::as_str)
            .or_else(|| item.get("id").and_then(Value::as_str))
        else {
            skipped += 1;
            continue;
        };
        if !eligible(name) || name.contains(['/', '\\']) {
            skipped += 1;
            continue;
        }
        let Some(value) = item
            .get("data")
            .and_then(|data| data.get("json"))
        else {
            skipped += 1;
            continue;
        };
        if !value.is_object() {
            skipped += 1;
            continue;
        }
        let Ok(text) = serde_json::to_vec_pretty(value) else {
            skipped += 1;
            continue;
        };
        if text.len() as u64 > MAX_FILE_BYTES {
            skipped += 1;
            continue;
        }
        let path = data_dir.join(name);
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, text).is_ok() && fs::rename(&tmp, &path).is_ok() {
            applied += 1;
        } else {
            skipped += 1;
        }
    }
    (applied, skipped)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exports_and_applies_progress_files() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(
            dir.path().join("local-library-progress-a.json"),
            br#"{"items":{"f/x":{"position":10,"duration":100}}}"#,
        )
        .unwrap();
        fs::write(dir.path().join("unrelated.json"), b"{}").unwrap();
        fs::write(dir.path().join("cloud-progress-q.json"), b"{bad").unwrap();

        let section = export(dir.path());
        let items = section["items"].as_array().unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0]["id"], "local-library-progress-a.json");

        let other = tempfile::tempdir().unwrap();
        let (applied, skipped) = apply(other.path(), &section);
        assert_eq!((applied, skipped), (1, 0));
        let text = fs::read_to_string(other.path().join("local-library-progress-a.json"))
            .unwrap();
        assert!(text.contains("\"position\": 10"));
    }

    #[test]
    fn rejects_bad_names_and_non_objects() {
        let dir = tempfile::tempdir().unwrap();
        let section = json!({"kind":"map","items":[
            {"id":"../evil.json","data":{"name":"../evil.json","json":{"a":1}}},
            {"id":"local-library-progress-x.json","data":{"json":[1,2]}}
        ]});
        let (applied, skipped) = apply(dir.path(), &section);
        assert_eq!((applied, skipped), (0, 2));
    }
}
