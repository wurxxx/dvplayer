use super::*;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::SystemTime;

impl DvPlayerAdapter {
    pub(super) fn clean_url(&self, raw: &str) -> Option<String> {
        let url = net::clean_web_url(raw.trim(), None)?;
        let policy = self.image_policy();
        net::authorize_url(&policy, &url).ok()?;
        Some(url)
    }

    pub fn image_source(&self, path: &str) -> Result<ImageSource> {
        let policy = self.image_policy();
        let path = net::authorize_url(&policy, path.trim())?;
        if self.definition.schema == protocol::SCHEMA_V2 && self.definition.has_image {
            self.definition.ensure_supported()?;
            // 只有解密图片会落盘。先检查当前权限，再按脚本收到的规范化 URL 查找。
            let cache_path = (self.has_capability("crypto") && self.has_capability("http"))
                .then(|| inline_cache_path(&self.data_dir, &self.manifest.asset_id, &path));
            if let Some(source) = cache_path.as_deref().and_then(inline_cached) {
                return Ok(source);
            }
            let value = self.call_protocol("image", json!({ "url": path }))?;
            let obj = value.as_object().ok_or_else(|| invalid_response("图片响应不是对象"))?;
            let raw = obj
                .get("url")
                .and_then(Value::as_str)
                .ok_or_else(|| invalid_response("图片响应没有可授权的 url"))?;
            let url = net::authorize_url(&policy, raw.trim())?;
            let mut headers = parse_headers(obj.get("headers"))?;
            if !headers.iter().any(|header| header.name.eq_ignore_ascii_case("user-agent")) {
                headers.extend(net::image_headers(&self.manifest.user_agent));
            }
            if let Some(decode) = obj.get("decode").filter(|v| !v.is_null()) {
                let Some(cache_path) = cache_path else {
                    return Err(MediaError::Custom {
                        code: "NOT_ALLOWED".into(),
                        message: "图片处理需要 http 和 crypto 能力".into(),
                        retryable: false,
                    });
                };
                let timeout = Duration::from_secs(12);
                let ctx = net::RequestContext {
                    policy: &policy,
                    cancel: &CancelToken::new(),
                    deadline: std::time::Instant::now() + timeout,
                };
                let spec = net::HttpRequestSpec {
                    url,
                    headers: headers.into_iter().map(|h| (h.name, h.value)).collect(),
                    timeout,
                    max_bytes: 2 * 1024 * 1024,
                    ..Default::default()
                };
                // 图片域对封面会偶发 403（签名 / 限流），同一张图立刻重试一次通常就过了。
                // 重试共用同一个 deadline，总耗时不会翻倍；只重试明确的瞬态状态。
                let mut attempt = 0;
                let response = loop {
                    let response = net::send(&ctx, &spec)?;
                    if response.status == 200 || attempt >= 1 || !retryable_image_status(response.status) {
                        break response;
                    }
                    attempt += 1;
                    std::thread::sleep(Duration::from_millis(250));
                };
                if response.status != 200 {
                    return Err(invalid_response(&format!("图片请求失败（HTTP {}）", response.status)));
                }
                return inline_image(&cache_path, decode, &response.body);
            }
            return Ok(ImageSource {
                url,
                headers,
                proxy: self.proxy.clone(),
                object_id: None,
            });
        }
        Ok(ImageSource {
            url: path,
            headers: net::image_headers(&self.manifest.user_agent),
            proxy: self.proxy.clone(),
            object_id: None,
        })
    }
}

// 偶发的拒绝 / 限流值得重试一次；4xx 的其它状态（过期 / 越权）重试也只是白打一次。
fn retryable_image_status(status: u16) -> bool {
    matches!(status, 403 | 408 | 425 | 429) || (500..600).contains(&status)
}

/// 解密后的封面先落到 `<dataDir>/custom-sources/inline-images/`，返回 `file://`。
/// 三端都读本地文件，省掉 base64 膨胀和三套 data URL 解码；命中缓存时完全跳过
/// 网络与解密；写盘失败仍回退 data URL，功能不丢。
fn inline_image(cache_path: &Path, spec: &Value, body: &[u8]) -> Result<ImageSource> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    if let Some(source) = inline_cached(cache_path) {
        return Ok(source);
    }
    fn block(value: &Value) -> Result<zeroize::Zeroizing<[u8; 16]>> {
        let mut out = zeroize::Zeroizing::new([0; 16]);
        let text = value.as_str().ok_or_else(|| invalid_response("缺少图片处理参数"))?;
        for (i, byte) in out.iter_mut().enumerate() {
            *byte = text.get(2 * i..2 * i + 2).and_then(|s| u8::from_str_radix(s, 16).ok())
                .ok_or_else(|| invalid_response("图片处理参数无效"))?;
        }
        Ok(out)
    }
    let bytes = crate::custom::crypto::aes(true, "cbc", &*block(&spec["key"])?, &*block(&spec["iv"])?,
        body, spec["padding"].as_str().unwrap_or_default())?;
    let mime = match bytes.as_slice() {
        [0xff, 0xd8, 0xff, ..] => "jpeg",
        [137, 80, 78, 71, 13, 10, 26, 10, ..] => "png",
        [b'R', b'I', b'F', b'F', _, _, _, _, b'W', b'E', b'B', b'P', ..] => "webp",
        _ => return Err(invalid_response("图片格式不受支持")),
    };
    if write_atomic(cache_path, &bytes).is_ok() {
        if INLINE_WRITES.fetch_add(1, Ordering::Relaxed) % 32 == 31 {
            if let Some(dir) = cache_path.parent() {
                clean_inline_cache(dir);
            }
        }
        if let Some(source) = image_from_file(cache_path) {
            return Ok(source);
        }
    }
    let mut url = format!("data:image/{mime};base64,");
    STANDARD.encode_string(bytes, &mut url);
    Ok(ImageSource { url, headers: Vec::new(), proxy: String::new(), object_id: None })
}

const INLINE_CACHE_SUBDIR: &str = "inline-images";
const INLINE_CACHE_BUDGET: u64 = 128 * 1024 * 1024;
const INLINE_CACHE_MAX_AGE: Duration = Duration::from_secs(30 * 24 * 60 * 60);
static INLINE_WRITES: AtomicUsize = AtomicUsize::new(0);
static TEMP_ID: AtomicUsize = AtomicUsize::new(0);
const INLINE_CACHE_MAX_FILES: usize = 4096;

fn inline_cache_path(data_dir: &str, asset_id: &str, url: &str) -> PathBuf {
    use sha2::{Digest, Sha256};
    let digest = Sha256::new()
        .chain_update(asset_id.as_bytes())
        .chain_update(b":")
        .chain_update(url.as_bytes())
        .finalize();
    let prefix = u128::from_be_bytes(digest[..16].try_into().unwrap());
    let name = format!("{prefix:032x}.img");
    crate::custom::store::root(data_dir).join(INLINE_CACHE_SUBDIR).join(name)
}

fn inline_cached(path: &Path) -> Option<ImageSource> {
    let meta = path.symlink_metadata().ok()?;
    if !meta.is_file()
        || meta.len() == 0
        || meta.modified().ok()?.elapsed().unwrap_or_default() > INLINE_CACHE_MAX_AGE
    {
        return None;
    }
    image_from_file(path)
}

fn image_from_file(path: &Path) -> Option<ImageSource> {
    let url = url::Url::from_file_path(path).ok()?.to_string();
    Some(ImageSource { url, headers: Vec::new(), proxy: String::new(), object_id: None })
}

/// 先写同目录临时文件再改名：中途失败不会留下半张坏图。
fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
    let tmp = path.with_extension(format!("tmp-{}-{id}", std::process::id()));
    let mut file = std::fs::File::create_new(&tmp)?;
    let written = file.write_all(bytes);
    drop(file);
    if let Err(err) = written.and_then(|_| std::fs::rename(&tmp, path)) {
        let _ = std::fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(())
}

/// 每 32 次写入清理一次，只淘汰已落盘的图片。
fn clean_inline_cache(dir: &Path) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    let now = SystemTime::now();
    let mut files: Vec<(SystemTime, u64, PathBuf)> = Vec::new();
    let mut total = 0u64;
    for entry in entries.flatten() {
        let path = entry.path();
        // 只清理已落盘的 .img，跳过并发写入中的临时文件（.tmp-*）。
        if path.extension().and_then(|e| e.to_str()) != Some("img") {
            continue;
        }
        let Ok(meta) = entry.metadata() else { continue };
        if !meta.is_file() {
            continue;
        }
        let modified = meta.modified().unwrap_or(now);
        if now.duration_since(modified).unwrap_or_default() > INLINE_CACHE_MAX_AGE {
            let _ = std::fs::remove_file(&path);
            continue;
        }
        total = total.saturating_add(meta.len());
        files.push((modified, meta.len(), path));
    }
    if total <= INLINE_CACHE_BUDGET && files.len() <= INLINE_CACHE_MAX_FILES {
        return;
    }
    files.sort_unstable_by_key(|entry| entry.0);
    let mut remaining = files.len();
    for (_, len, path) in files {
        if total <= INLINE_CACHE_BUDGET && remaining <= INLINE_CACHE_MAX_FILES {
            break;
        }
        if std::fs::remove_file(&path).is_ok() {
            remaining -= 1;
            total = total.saturating_sub(len);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn image_transform_only_returns_supported_image_data() {
        let spec = json!({"algorithm":"aes-cbc", "padding":"pkcs7",
            "key":"00000000000000000000000000000000", "iv":"00000000000000000000000000000000"});
        let response = json!({"url":"https://img.example.com/image", "decode":spec});
        protocol::validate_response(Method::Image, &response).unwrap();
        for field in ["key", "iv", "padding", "algorithm"] {
            let mut bad = response.clone();
            bad["decode"][field] = json!("invalid");
            assert!(protocol::validate_response(Method::Image, &bad).is_err());
        }
        let seal = |data: &[u8]| crate::custom::crypto::aes(false, "cbc", &[0; 16], &[0; 16], data, "pkcs7").unwrap();
        let dir = tempfile::tempdir().unwrap();
        let bad = dir.path().join("bad.img");
        let ok = dir.path().join("ok.img");
        assert!(inline_image(&bad, &spec, &seal(b"<html>")).is_err());
        let image = inline_image(&ok, &spec, &seal(b"\xff\xd8\xff")).unwrap();
        assert!(image.url.starts_with("file://"), "{}", image.url);
        assert!(image.headers.is_empty());
        let local = url::Url::parse(&image.url).unwrap().to_file_path().unwrap();
        assert_eq!(std::fs::read(local).unwrap(), &[0xff, 0xd8, 0xff]);
        // 同一键第二次直接命中文件，不再解密。
        let again = inline_image(&ok, &spec, &seal(b"<html>")).unwrap();
        assert_eq!(again.url, image.url);
    }

    #[test]
    fn cleanup_skips_temporary_files_and_non_images() {
        let dir = tempfile::tempdir().unwrap();
        let old = SystemTime::now() - INLINE_CACHE_MAX_AGE - Duration::from_secs(60);
        for name in ["old.img", "pending.tmp-1", "other.bin"] {
            let file = std::fs::File::create(dir.path().join(name)).unwrap();
            file.set_modified(old).unwrap();
        }
        let current = dir.path().join("current.img");
        write_atomic(&current, b"current").unwrap();
        clean_inline_cache(dir.path());
        assert!(!dir.path().join("old.img").exists());
        assert!(dir.path().join("pending.tmp-1").exists());
        assert!(dir.path().join("other.bin").exists());
        assert_eq!(std::fs::read(current).unwrap(), b"current");
    }
}
