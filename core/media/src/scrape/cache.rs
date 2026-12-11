//! 刮削结果与 NFO/海报的本地缓存。
//!
//! 位置：`<dataDir>/scrape-cache/`
//! - `index.json`：`key -> CachedScrape`，key = `sourceId/itemId`；
//! - `posters/<sha256>.<ext>`：复制过来的海报；
//! - `nfo/<sha256>.nfo`：复制过来的 NFO 原文。
//!
//! 所有写入先写 `.tmp` 再 rename。`index.json` 损坏时改名成 `.bak` 并重建，
//! 不让坏文件永久卡住刮削。同步包里的 `scrapes` 分区由 [`ScrapeCache::section`]
//! 导出、[`ScrapeCache::apply_section`] 应用；图片按上限内联，超限跳过。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::models::Person;

pub const CACHE_DIR: &str = "scrape-cache";
pub const INDEX_FILE: &str = "index.json";
pub const CACHE_VERSION: u32 = 1;
/// 本地复制海报的上限；超过的图不缓存，避免把磁盘塞满。
pub const MAX_POSTER_BYTES: u64 = 8 * 1024 * 1024;
/// 同步分区里单张海报的上限（base64 前的原始字节）。
pub const MAX_SYNC_POSTER_BYTES: usize = 512 * 1024;
/// 同步分区里单个 NFO 的上限。
pub const MAX_SYNC_NFO_BYTES: usize = 256 * 1024;
/// 一个同步分区里所有内联文件的上限，留出 4 MiB 包的余量。
pub const MAX_SYNC_BLOB_BYTES: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct StoredFile {
    /// 相对 `scrape-cache/` 的路径，如 `posters/ab12.jpg`。
    pub path: String,
    pub mime: String,
    pub bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct CachedScrape {
    pub source_id: String,
    pub item_id: String,
    pub title: Option<String>,
    pub original_title: Option<String>,
    pub overview: Option<String>,
    pub year: Option<i32>,
    pub rating: Option<f64>,
    pub runtime_seconds: Option<u64>,
    pub genres: Vec<String>,
    pub people: Vec<Person>,
    pub season: Option<i32>,
    pub episode: Option<i32>,
    pub tmdb_id: Option<String>,
    pub imdb_id: Option<String>,
    pub poster: Option<StoredFile>,
    pub nfo: Option<StoredFile>,
    /// 网盘缩略图；没有本地海报时界面可以用它兜底（会请求网盘 CDN）。
    pub thumb_url: Option<String>,
    pub updated_at: i64,
    /// `name` / `nfo` / `tmdb`。
    pub origin: String,
}

impl CachedScrape {
    pub fn key(&self) -> String {
        key_of(&self.source_id, &self.item_id)
    }

    pub fn display_title(&self) -> Option<&str> {
        self.title
            .as_deref()
            .or(self.original_title.as_deref())
    }
}

pub fn key_of(source_id: &str, item_id: &str) -> String {
    format!("{source_id}/{item_id}")
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct IndexFile {
    #[serde(default)]
    version: u32,
    #[serde(default)]
    items: BTreeMap<String, CachedScrape>,
}

impl IndexFile {
    fn valid(&self) -> bool {
        self.version == CACHE_VERSION
    }
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CacheStats {
    pub items: usize,
    pub poster_bytes: u64,
    pub nfo_bytes: u64,
}

impl CacheStats {
    pub fn total_bytes(&self) -> u64 {
        self.poster_bytes + self.nfo_bytes
    }
}

pub struct ScrapeCache {
    dir: PathBuf,
    index: IndexFile,
}

impl ScrapeCache {
    /// 打开（必要时重建）缓存。目录创建失败时退化成只读空缓存，不 panic。
    pub fn open(data_dir: &Path) -> Self {
        let dir = data_dir.join(CACHE_DIR);
        let _ = fs::create_dir_all(dir.join("posters"));
        let _ = fs::create_dir_all(dir.join("nfo"));
        let mut index = IndexFile {
            version: CACHE_VERSION,
            items: BTreeMap::new(),
        };
        let path = dir.join(INDEX_FILE);
        if let Ok(bytes) = fs::read(&path) {
            match serde_json::from_slice::<IndexFile>(&bytes) {
                Ok(parsed) if parsed.valid() => index = parsed,
                _ => {
                    // 留一份现场，方便排查；随后重建空索引。
                    let backup = path.with_extension(format!("json.bad-{}", now_seconds()));
                    let _ = fs::rename(&path, backup);
                }
            }
        }
        Self { dir, index }
    }

    pub fn get(&self, source_id: &str, item_id: &str) -> Option<&CachedScrape> {
        self.index.items.get(&key_of(source_id, item_id))
    }

    pub fn all(&self) -> impl Iterator<Item = &CachedScrape> {
        self.index.items.values()
    }

    pub fn stats(&self) -> CacheStats {
        let mut stats = CacheStats {
            items: self.index.items.len(),
            ..CacheStats::default()
        };
        for item in self.index.items.values() {
            if let Some(poster) = &item.poster {
                stats.poster_bytes = stats.poster_bytes.saturating_add(poster.bytes);
            }
            if let Some(nfo) = &item.nfo {
                stats.nfo_bytes = stats.nfo_bytes.saturating_add(nfo.bytes);
            }
        }
        stats
    }

    pub fn put(&mut self, item: CachedScrape) {
        self.index.items.insert(item.key(), item);
    }

    pub fn save(&self) {
        if self.dir.as_os_str().is_empty() {
            return;
        }
        let _ = fs::create_dir_all(&self.dir);
        let text = match serde_json::to_vec_pretty(&self.index) {
            Ok(text) => text,
            Err(_) => return,
        };
        let path = self.dir.join(INDEX_FILE);
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, text).is_ok() {
            let _ = fs::rename(&tmp, &path);
        }
    }

    /// 把本地文件复制进缓存；返回相对路径。
    pub fn store_file(
        &self,
        kind: FileKind,
        source: &Path,
    ) -> Option<StoredFile> {
        let meta = fs::metadata(source).ok()?;
        if !meta.is_file() {
            return None;
        }
        let limit = match kind {
            FileKind::Poster => MAX_POSTER_BYTES,
            FileKind::Nfo => 1024 * 1024,
        };
        if meta.len() == 0 || meta.len() > limit {
            return None;
        }
        let bytes = fs::read(source).ok()?;
        self.store_bytes(kind, &bytes, extension_of(source))
    }

    /// 保存内存里的文件（TMDB 下载的海报等）。
    pub fn store_bytes(&self, kind: FileKind, bytes: &[u8], ext: &str) -> Option<StoredFile> {
        if bytes.is_empty() {
            return None;
        }
        let limit = match kind {
            FileKind::Poster => MAX_POSTER_BYTES as usize,
            FileKind::Nfo => 1024 * 1024,
        };
        if bytes.len() > limit {
            return None;
        }
        let hash = sha256_hex(bytes);
        let folder = match kind {
            FileKind::Poster => "posters",
            FileKind::Nfo => "nfo",
        };
        let ext = clean_ext(ext, kind);
        let rel = format!("{folder}/{hash}.{ext}");
        let full = self.dir.join(&rel);
        if !full.exists() {
            let _ = fs::create_dir_all(self.dir.join(folder));
            let tmp = full.with_extension(format!("{ext}.tmp"));
            if fs::write(&tmp, bytes).is_ok() {
                let _ = fs::rename(&tmp, &full);
            }
        }
        Some(StoredFile {
            path: rel,
            mime: mime_of(kind, ext),
            bytes: bytes.len() as u64,
        })
    }

    pub fn absolute_path(&self, file: &StoredFile) -> PathBuf {
        self.dir.join(&file.path)
    }

    /// 导出成同步核心认识的 `map` 分区。超过上限的图片/NFO 不内联，只留元数据。
    pub fn section(&self) -> Value {
        let mut blobs = 0usize;
        let mut items = Vec::new();
        for item in self.index.items.values() {
            let mut data = serde_json::to_value(item).unwrap_or(Value::Null);
            if let Some(object) = data.as_object_mut() {
                object.remove("poster");
                object.remove("nfo");
                if let Some(poster) = &item.poster {
                    if let Some(encoded) = self.encode_blob(poster, MAX_SYNC_POSTER_BYTES, &mut blobs)
                    {
                        object.insert("posterData".to_owned(), encoded);
                    }
                }
                if let Some(nfo) = &item.nfo {
                    if let Some(encoded) = self.encode_blob(nfo, MAX_SYNC_NFO_BYTES, &mut blobs) {
                        object.insert("nfoData".to_owned(), encoded);
                    }
                }
            }
            items.push(json!({
                "id": item.key(),
                "data": data,
            }));
        }
        json!({
            "kind": "map",
            "items": items,
        })
    }

    fn encode_blob(
        &self,
        file: &StoredFile,
        per_file_limit: usize,
        total: &mut usize,
    ) -> Option<Value> {
        if file.bytes as usize > per_file_limit {
            return None;
        }
        if total.saturating_add(file.bytes as usize) > MAX_SYNC_BLOB_BYTES {
            return None;
        }
        let bytes = fs::read(self.absolute_path(file)).ok()?;
        if bytes.len() > per_file_limit || total.saturating_add(bytes.len()) > MAX_SYNC_BLOB_BYTES {
            return None;
        }
        *total += bytes.len();
        Some(json!({
            "mime": file.mime,
            "bytes": bytes.len(),
            "data": B64.encode(bytes),
        }))
    }

    /// 应用同步回来的分区。返回写入条数与跳过条数。
    pub fn apply_section(&mut self, section: &Value) -> (usize, usize) {
        let Some(items) = section.get("items").and_then(Value::as_array) else {
            return (0, 0);
        };
        let mut applied = 0;
        let mut skipped = 0;
        for item in items {
            if item.get("deleted").and_then(Value::as_bool).unwrap_or(false) {
                continue;
            }
            let Some(id) = item.get("id").and_then(Value::as_str) else {
                skipped += 1;
                continue;
            };
            let Some(data) = item.get("data") else {
                skipped += 1;
                continue;
            };
            let mut parsed: CachedScrape = match serde_json::from_value(data.clone()) {
                Ok(parsed) => parsed,
                Err(_) => {
                    skipped += 1;
                    continue;
                }
            };
            // 内联文件优先；没有就保留本机已有文件。
            let existing = self.index.items.get(id).cloned();
            parsed.poster = self
                .decode_blob(data.get("posterData"), FileKind::Poster)
                .or_else(|| existing.as_ref().and_then(|item| item.poster.clone()));
            parsed.nfo = self
                .decode_blob(data.get("nfoData"), FileKind::Nfo)
                .or_else(|| existing.as_ref().and_then(|item| item.nfo.clone()));
            if parsed.source_id.is_empty() || parsed.item_id.is_empty() {
                if let Some((source, item_id)) = id.split_once('/') {
                    parsed.source_id = source.to_string();
                    parsed.item_id = item_id.to_string();
                }
            }
            self.index.items.insert(id.to_string(), parsed);
            applied += 1;
        }
        (applied, skipped)
    }

    fn decode_blob(&self, value: Option<&Value>, kind: FileKind) -> Option<StoredFile> {
        let value = value?;
        let data = value.get("data").and_then(Value::as_str)?;
        let mime = value
            .get("mime")
            .and_then(Value::as_str)
            .unwrap_or("application/octet-stream");
        let limit = match kind {
            FileKind::Poster => MAX_POSTER_BYTES as usize,
            FileKind::Nfo => 1024 * 1024,
        };
        // 预筛：base64 解码后最多是编码长度的 3/4（取整误差至多 2 字节，留 4 字节
        // 余量保证不误杀），明显超限的大包直接拒掉，不再整块解码出内存尖峰。
        if data.len().saturating_mul(3) / 4 > limit + 4 {
            return None;
        }
        let bytes = B64.decode(data).ok()?;
        if bytes.is_empty() || bytes.len() > limit {
            return None;
        }
        let ext = mime_extension(mime, kind);
        self.store_bytes(kind, &bytes, ext)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FileKind {
    Poster,
    Nfo,
}

fn clean_ext(ext: &str, kind: FileKind) -> &'static str {
    let ext = ext.trim_start_matches('.').to_ascii_lowercase();
    match kind {
        FileKind::Poster => match ext.as_str() {
            "png" => "png",
            "webp" => "webp",
            _ => "jpg",
        },
        FileKind::Nfo => "nfo",
    }
}

fn mime_of(kind: FileKind, ext: &str) -> String {
    match kind {
        FileKind::Nfo => "text/xml".to_owned(),
        FileKind::Poster => match ext {
            "png" => "image/png".to_owned(),
            "webp" => "image/webp".to_owned(),
            _ => "image/jpeg".to_owned(),
        },
    }
}

fn mime_extension(mime: &str, kind: FileKind) -> &'static str {
    match kind {
        FileKind::Nfo => "nfo",
        FileKind::Poster => match mime {
            "image/png" => "png",
            "image/webp" => "webp",
            _ => "jpg",
        },
    }
}

fn extension_of(path: &Path) -> &str {
    path.extension().and_then(|ext| ext.to_str()).unwrap_or("")
}

fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let digest = hasher.finalize();
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

fn now_seconds() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(source: &str, id: &str, title: &str) -> CachedScrape {
        CachedScrape {
            source_id: source.to_owned(),
            item_id: id.to_owned(),
            title: Some(title.to_owned()),
            origin: "name".into(),
            updated_at: 1,
            ..CachedScrape::default()
        }
    }

    #[test]
    fn round_trips_index_and_recovers_from_corruption() {
        let dir = tempfile::tempdir().unwrap();
        let mut cache = ScrapeCache::open(dir.path());
        cache.put(item("s", "f/a", "A"));
        cache.save();

        let cache = ScrapeCache::open(dir.path());
        assert_eq!(cache.get("s", "f/a").unwrap().title.as_deref(), Some("A"));

        // 破坏 index.json，重新打开应重建而不是 panic。
        fs::write(dir.path().join(CACHE_DIR).join(INDEX_FILE), b"{broken").unwrap();
        let cache = ScrapeCache::open(dir.path());
        assert!(cache.all().next().is_none());
    }

    #[test]
    fn stores_poster_and_exports_section() {
        let dir = tempfile::tempdir().unwrap();
        let mut cache = ScrapeCache::open(dir.path());
        let mut entry = item("s", "f/a", "A");
        entry.poster = cache.store_bytes(FileKind::Poster, b"poster-bytes", "jpg");
        assert!(entry.poster.is_some());
        cache.put(entry);
        cache.save();

        let section = cache.section();
        let items = section.get("items").unwrap().as_array().unwrap();
        assert_eq!(items.len(), 1);
        assert!(items[0].get("data").unwrap().get("posterData").is_some());

        // 换一台设备应用，图片应重新落盘。
        let other = tempfile::tempdir().unwrap();
        let mut target = ScrapeCache::open(other.path());
        let (applied, skipped) = target.apply_section(&section);
        assert_eq!((applied, skipped), (1, 0));
        let restored = target.get("s", "f/a").unwrap();
        assert_eq!(restored.title.as_deref(), Some("A"));
        let poster = restored.poster.as_ref().unwrap();
        assert!(target.absolute_path(poster).is_file());
        assert_eq!(target.stats().poster_bytes, 12);
    }

    #[test]
    fn oversized_blob_is_not_inlined() {
        let dir = tempfile::tempdir().unwrap();
        let cache = ScrapeCache::open(dir.path());
        let big = vec![0u8; MAX_SYNC_POSTER_BYTES + 1];
        let file = cache.store_bytes(FileKind::Poster, &big, "jpg").unwrap();
        let mut entry = item("s", "f/b", "B");
        entry.poster = Some(file);
        let mut cache = cache;
        cache.put(entry);
        let section = cache.section();
        let data = &section["items"][0]["data"];
        assert!(data.get("posterData").is_none());
        assert_eq!(data["title"], "B");
    }

    #[test]
    fn key_is_stable() {
        assert_eq!(key_of("source", "f/a"), "source/f/a");
    }
}
