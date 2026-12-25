//! 自定义源密码学：DVENC 导入容器与 DVPlayer 宿主密码学原语。
//!
//! DVENC v1 固定头部（36 字节，全部作为 AEAD AAD）：
//!
//! ```text
//! 0..5   "DVENC"
//! 5      version = 1
//! 6      suite   = 1 (XChaCha20-Poly1305, 原始 32 字节密钥)
//! 7      flags   (bit0 = 带发布者签名；其余保留必须为 0)
//! 8..12  原始字节长度 u16 LE 前置两个保留字节 + u32 LE
//! 12..36 随机 24 字节 nonce
//! 36..   密文 + 16 字节 Poly1305 标签
//! ```
//!
//! 明文是版本化二进制信封：
//! `[inner_version u8][format u8][reserved u16 LE][original_len u32 LE][original bytes][signature bytes?]`。
//! 签名不验证身份，只记录存在；`publisher` 字符串不证明身份。

use aes::cipher::{block_padding::Pkcs7, BlockDecryptMut, BlockEncryptMut, KeyIvInit, StreamCipher};
use aes::{Aes128, Aes192, Aes256};
use base64::engine::general_purpose::{STANDARD as B64_STD, URL_SAFE, URL_SAFE_NO_PAD};
use base64::Engine as _;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression;
use md5::Md5;
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha512};
use sm3::Sm3;
use std::io::{Read, Write};
use zeroize::Zeroizing;

use crate::error::{MediaError, Result};

pub const MAGIC: &[u8; 5] = b"DVENC";
pub const CONTAINER_VERSION: u8 = 1;
pub const CONTAINER_VERSION_WITH_ICON: u8 = 2;
pub const CONTAINER_VERSION_V3: u8 = 3;
pub const SUITE_XCHACHA20_POLY1305: u8 = 1;
pub const HEADER_LEN: usize = 36;
pub const NONCE_LEN: usize = 24;
pub const TAG_LEN: usize = 16;
pub const KEY_LEN: usize = 32;
pub const INNER_VERSION: u8 = 1;
pub const INNER_VERSION_WITH_ICON: u8 = 2;
pub const INNER_VERSION_V3: u8 = 3;
/// 解码后原始源字节上限（与导入输入上限一致）。
pub const MAX_SOURCE_BYTES: usize = 5 * 1024 * 1024;
/// 可选图标只接受有界位图，不能塞脚本或任意文件。
pub const MAX_ICON_BYTES: usize = 128 * 1024;
/// 明文信封上限：原始字节 + 签名 + 可选图标 + 固定头。
pub const MAX_PLAIN_BYTES: usize = MAX_SOURCE_BYTES + 64 * 1024 + MAX_ICON_BYTES + 16;
/// 压缩前/解压后的宿主响应上限。
pub const MAX_CRYPTO_BYTES: usize = 8 * 1024 * 1024;

/// 容器里的格式码；实际导入仍按字节识别，这里只是元数据。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum FormatCode {
    Unknown = 0,
    DvPlayerJs = 2,
    TvBoxJson = 3,
    JsonOther = 4,
    PlaylistText = 5,
}

impl FormatCode {
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            0 => Some(Self::Unknown),
            2 => Some(Self::DvPlayerJs),
            3 => Some(Self::TvBoxJson),
            4 => Some(Self::JsonOther),
            5 => Some(Self::PlaylistText),
            _ => None,
        }
    }
}

#[derive(Clone)]
pub struct DecryptedContainer {
    pub format: FormatCode,
    pub bytes: Zeroizing<Vec<u8>>,
    pub icon: Vec<u8>,
    pub signature: Vec<u8>,
}

impl std::fmt::Debug for DecryptedContainer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DecryptedContainer")
            .field("format", &self.format)
            .field("bytes", &format_args!("<{} bytes>", self.bytes.len()))
            .field("icon", &self.icon.len())
            .field("signature", &self.signature.len())
            .finish()
    }
}

/// 客户端固定内置的源文件封装密钥；构建期 `DVPLAYER_SOURCE_KEY` 可覆盖，
/// 缺省必须可用，否则发布包和第三方自建包无法打开 `.enc` 源文件。
pub fn builtin_key_text() -> Option<Zeroizing<String>> {
    if let Some(text) = option_env!("DVPLAYER_SOURCE_KEY")
        .map(str::trim)
        .filter(|text| !text.is_empty())
    {
        return Some(Zeroizing::new(text.to_string()));
    }
    Some(Zeroizing::new(
        "GL_I3dUta9alcMvNMR6oKPeq6qD7RkRe5ermZttymUo".to_string(),
    ))
}

/// 解析 Base64URL（或标准 Base64）交付的 32 字节源密钥。
pub fn parse_key(text: &str) -> Result<Zeroizing<[u8; KEY_LEN]>> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return Err(MediaError::Custom {
            code: "KEY_REQUIRED".into(),
            message: "缺少源文件密钥".into(),
            retryable: false,
        });
    }
    if trimmed.len() > 256 {
        return Err(key_error());
    }
    let decoded = URL_SAFE_NO_PAD
        .decode(trimmed)
        .or_else(|_| URL_SAFE.decode(trimmed))
        .or_else(|_| B64_STD.decode(trimmed))
        .map_err(|_| key_error())?;
    if decoded.len() != KEY_LEN {
        return Err(key_error());
    }
    let mut key = Zeroizing::new([0u8; KEY_LEN]);
    key.copy_from_slice(&decoded);
    Ok(key)
}

fn key_error() -> MediaError {
    MediaError::Custom {
        code: "INVALID_KEY".into(),
        message: "源文件密钥格式无效".into(),
        retryable: false,
    }
}

fn corrupt(message: &str) -> MediaError {
    MediaError::Custom {
        code: "CORRUPT_PACKAGE".into(),
        message: format!("加密导入包已损坏：{message}"),
        retryable: false,
    }
}

fn unsupported(message: &str) -> MediaError {
    MediaError::Custom {
        code: "UNSUPPORTED_CONTAINER".into(),
        message: message.to_string(),
        retryable: false,
    }
}

/// 文件是否以 DVENC 头开头。
pub fn looks_encrypted(bytes: &[u8]) -> bool {
    bytes.len() >= MAGIC.len() && &bytes[..MAGIC.len()] == MAGIC
}

/// 用导入密钥解出一个容器。磁盘上只保留密文，调用方决定是否把明文留在内存。
pub fn open_container(bytes: &[u8], key: &Zeroizing<[u8; KEY_LEN]>) -> Result<DecryptedContainer> {
    if bytes.len() > MAX_PLAIN_BYTES + HEADER_LEN + TAG_LEN {
        return Err(MediaError::Custom {
            code: "PACKAGE_TOO_LARGE".into(),
            message: "导入包超过 5 MiB 上限".into(),
            retryable: false,
        });
    }
    if bytes.len() < HEADER_LEN + TAG_LEN || !looks_encrypted(bytes) {
        return Err(corrupt("缺少 DVENC 头或长度不足"));
    }
    let version = bytes[5];
    if version != CONTAINER_VERSION && version != CONTAINER_VERSION_WITH_ICON && version != CONTAINER_VERSION_V3 {
        return Err(unsupported("不支持的 DVENC 版本"));
    }
    let suite = bytes[6];
    if suite != SUITE_XCHACHA20_POLY1305 {
        return Err(unsupported("不支持的加密套件"));
    }
    let flags = bytes[7];
    let allowed_flags = if version == CONTAINER_VERSION { 0x01 } else { 0x03 };
    if flags & !allowed_flags != 0 {
        return Err(unsupported("导入包使用了未支持的扩展标志"));
    }
    let plain_len = u32::from_le_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]) as usize;
    if plain_len > MAX_PLAIN_BYTES {
        return Err(MediaError::Custom {
            code: "PACKAGE_TOO_LARGE".into(),
            message: "加密包内的源超过 5 MiB 上限".into(),
            retryable: false,
        });
    }
    if bytes.len() != HEADER_LEN + plain_len + TAG_LEN {
        return Err(corrupt("长度与头部声明不一致"));
    }
    let header = &bytes[..HEADER_LEN];
    let nonce = XNonce::try_from(&bytes[12..36]).map_err(|_| corrupt("nonce 长度无效"))?;
    let cipher = XChaCha20Poly1305::new_from_slice(&key[..])
        .map_err(|_| MediaError::Other("加密密钥长度无效".into()))?;
    let plain = cipher
        .decrypt(&nonce, Payload { msg: &bytes[HEADER_LEN..], aad: header })
        .map_err(|_| MediaError::Custom {
            code: "DECRYPT_FAILED".into(),
            message: "导入密钥不正确或文件已被篡改".into(),
            retryable: false,
        })?;
    if plain.len() != plain_len {
        return Err(corrupt("明文长度不一致"));
    }
    let plain = Zeroizing::new(plain);
    if plain.len() < 8 {
        return Err(corrupt("内部信封版本无效"));
    }
    let inner_version = plain[0];
    let expected_inner = match version {
        CONTAINER_VERSION => INNER_VERSION,
        CONTAINER_VERSION_WITH_ICON => INNER_VERSION_WITH_ICON,
        CONTAINER_VERSION_V3 => INNER_VERSION_V3,
        _ => return Err(unsupported("不支持的 DVENC 版本")),
    };
    if inner_version != expected_inner {
        return Err(corrupt("容器版本不一致"));
    }
    let format = FormatCode::from_u8(plain[1]).ok_or_else(|| corrupt("未知来源格式"))?;
    if inner_version == INNER_VERSION {
        if plain[2] != 0 || plain[3] != 0 {
            return Err(corrupt("内部信封保留字段非零"));
        }
        let original_len = u32::from_le_bytes([plain[4], plain[5], plain[6], plain[7]]) as usize;
        if original_len > MAX_SOURCE_BYTES || plain.len() < 8 + original_len {
            return Err(corrupt("原始字节长度越界"));
        }
        let original = Zeroizing::new(plain[8..8 + original_len].to_vec());
        let signature = plain[8 + original_len..].to_vec();
        if signature.len() > 64 * 1024 {
            return Err(corrupt("签名段超长"));
        }
        if (flags & 0x01 != 0) != !signature.is_empty() {
            return Err(corrupt("签名标志与内容不一致"));
        }
        return Ok(DecryptedContainer { format, bytes: original, icon: Vec::new(), signature });
    }

    if plain.len() < 12 || plain[2] & !0x03 != 0 || plain[3] != 0 {
        return Err(corrupt("内部信封头无效"));
    }
    if plain[2] != flags {
        return Err(corrupt("图标或签名标志与内容不一致"));
    }
    let original_len = u32::from_le_bytes([plain[4], plain[5], plain[6], plain[7]]) as usize;
    let icon_len = u32::from_le_bytes([plain[8], plain[9], plain[10], plain[11]]) as usize;
    if original_len > MAX_SOURCE_BYTES || icon_len > MAX_ICON_BYTES || plain.len() < 12 + original_len + icon_len {
        return Err(corrupt("原始字节或图标长度越界"));
    }
    let mut cursor = 12;
    let original = Zeroizing::new(plain[cursor..cursor + original_len].to_vec());
    cursor += original_len;
    let icon = plain[cursor..cursor + icon_len].to_vec();
    cursor += icon_len;
    let signature = plain[cursor..].to_vec();
    if signature.len() > 64 * 1024 {
        return Err(corrupt("签名段超长"));
    }
    if (flags & 0x01 != 0) != !signature.is_empty() || (flags & 0x02 != 0) != !icon.is_empty() {
        return Err(corrupt("图标或签名标志与内容不一致"));
    }
    Ok(DecryptedContainer { format, bytes: original, icon, signature })
}

/// 打一个 DVENC 包（测试与私有作者工具使用；不暴露到 FFI）。
pub fn seal_container(
    original: &[u8],
    format: FormatCode,
    signature: &[u8],
    key: &Zeroizing<[u8; KEY_LEN]>,
    nonce: Option<[u8; NONCE_LEN]>,
) -> Result<Vec<u8>> {
    seal_container_with_icon(original, format, signature, &[], key, nonce)
}

/// 打一个旧版可选携带图标的 DVENC 包；旧版无图标包仍兼容。
pub fn seal_container_with_icon(
    original: &[u8],
    format: FormatCode,
    signature: &[u8],
    icon: &[u8],
    key: &Zeroizing<[u8; KEY_LEN]>,
    nonce: Option<[u8; NONCE_LEN]>,
) -> Result<Vec<u8>> {
    let version = if icon.is_empty() { CONTAINER_VERSION } else { CONTAINER_VERSION_WITH_ICON };
    seal_container_version(original, format, signature, icon, key, nonce, version)
}

/// 打一个 v3 DVENC 包。v3 即使没有图标也使用扩展信封，旧核心会拒绝其外层版本。
pub fn seal_container_v3(
    original: &[u8],
    format: FormatCode,
    signature: &[u8],
    key: &Zeroizing<[u8; KEY_LEN]>,
    nonce: Option<[u8; NONCE_LEN]>,
) -> Result<Vec<u8>> {
    seal_container_with_icon_v3(original, format, signature, &[], key, nonce)
}

/// 打一个 v3 DVENC 包；源、图标和签名都在同一个认证信封内。
pub fn seal_container_with_icon_v3(
    original: &[u8],
    format: FormatCode,
    signature: &[u8],
    icon: &[u8],
    key: &Zeroizing<[u8; KEY_LEN]>,
    nonce: Option<[u8; NONCE_LEN]>,
) -> Result<Vec<u8>> {
    seal_container_version(original, format, signature, icon, key, nonce, CONTAINER_VERSION_V3)
}

fn seal_container_version(
    original: &[u8],
    format: FormatCode,
    signature: &[u8],
    icon: &[u8],
    key: &Zeroizing<[u8; KEY_LEN]>,
    nonce: Option<[u8; NONCE_LEN]>,
    version: u8,
) -> Result<Vec<u8>> {
    if original.len() > MAX_SOURCE_BYTES {
        return Err(MediaError::Custom {
            code: "PACKAGE_TOO_LARGE".into(),
            message: "源超过 5 MiB 上限".into(),
            retryable: false,
        });
    }
    if signature.len() > 64 * 1024 {
        return Err(corrupt("签名段超长"));
    }
    if icon.len() > MAX_ICON_BYTES {
        return Err(MediaError::Custom {
            code: "ICON_TOO_LARGE".into(),
            message: "图标超过 128 KiB 上限".into(),
            retryable: false,
        });
    }
    let flags = (if signature.is_empty() { 0 } else { 0x01 }) | (if icon.is_empty() { 0 } else { 0x02 });
    let extended_header = version != CONTAINER_VERSION;
    let header_bytes = if extended_header { 12 } else { 8 };
    let mut plain = Vec::with_capacity(header_bytes + original.len() + icon.len() + signature.len());
    plain.push(match version {
        CONTAINER_VERSION => INNER_VERSION,
        CONTAINER_VERSION_WITH_ICON => INNER_VERSION_WITH_ICON,
        CONTAINER_VERSION_V3 => INNER_VERSION_V3,
        _ => return Err(unsupported("不支持的 DVENC 版本")),
    });
    plain.push(format as u8);
    plain.push(if extended_header { flags } else { 0 });
    plain.push(0);
    plain.extend_from_slice(&(original.len() as u32).to_le_bytes());
    if extended_header {
        plain.extend_from_slice(&(icon.len() as u32).to_le_bytes());
    }
    plain.extend_from_slice(original);
    plain.extend_from_slice(icon);
    plain.extend_from_slice(signature);
    if plain.len() > MAX_PLAIN_BYTES {
        return Err(MediaError::Custom {
            code: "PACKAGE_TOO_LARGE".into(),
            message: "加密包内容超过上限".into(),
            retryable: false,
        });
    }
    let nonce = match nonce {
        Some(value) => value,
        None => {
            let mut out = [0u8; NONCE_LEN];
            getrandom::fill(&mut out).map_err(|_| MediaError::Other("随机源不可用".into()))?;
            out
        }
    };
    let mut header = [0u8; HEADER_LEN];
    header[..5].copy_from_slice(MAGIC);
    header[5] = version;
    header[6] = SUITE_XCHACHA20_POLY1305;
    header[7] = flags;
    header[8..12].copy_from_slice(&(plain.len() as u32).to_le_bytes());
    header[12..36].copy_from_slice(&nonce);
    let cipher = XChaCha20Poly1305::new_from_slice(&key[..])
        .map_err(|_| MediaError::Other("加密密钥长度无效".into()))?;
    let nonce_ref = XNonce::try_from(&nonce[..]).map_err(|_| MediaError::Other("nonce 长度无效".into()))?;
    let ciphertext = cipher
        .encrypt(&nonce_ref, Payload { msg: &plain, aad: &header })
        .map_err(|_| MediaError::Other("加密失败".into()))?;
    let mut out = Vec::with_capacity(HEADER_LEN + ciphertext.len());
    out.extend_from_slice(&header);
    out.extend_from_slice(&ciphertext);
    zeroize::Zeroize::zeroize(&mut plain);
    Ok(out)
}

/// 生成一个随机 32 字节导入密钥（Base64URL，无填充）。
pub fn generate_key_b64() -> Result<String> {
    let mut key = Zeroizing::new([0u8; KEY_LEN]);
    getrandom::fill(&mut key[..]).map_err(|_| MediaError::Other("随机源不可用".into()))?;
    Ok(URL_SAFE_NO_PAD.encode(&key[..]))
}

// —— DVPlayer 宿主 crypto 原语 ——

pub fn random_base64(n: usize) -> Result<String> {
    if n > 1024 * 1024 {
        return Err(host_error("INVALID_ARGUMENT", "随机字节数过大"));
    }
    let mut out = vec![0u8; n];
    getrandom::fill(&mut out).map_err(|_| host_error("CRYPTO_FAILED", "随机源不可用"))?;
    Ok(B64_STD.encode(out))
}

pub fn hash_base64(algo: &str, input: &[u8]) -> Result<String> {
    let digest: Vec<u8> = match algo.to_ascii_lowercase().as_str() {
        "md5" => Md5::digest(input).to_vec(),
        "sha1" => Sha1::digest(input).to_vec(),
        "sha256" => Sha256::digest(input).to_vec(),
        "sha512" => Sha512::digest(input).to_vec(),
        "sm3" => Sm3::digest(input).to_vec(),
        _ => return Err(host_error("UNSUPPORTED", "不支持的哈希算法")),
    };
    Ok(B64_STD.encode(digest))
}

pub fn gzip_base64(input: &[u8]) -> Result<String> {
    if input.len() > MAX_CRYPTO_BYTES {
        return Err(host_error("TOO_LARGE", "输入超过上限"));
    }
    let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
    encoder.write_all(input).map_err(|_| host_error("CRYPTO_FAILED", "压缩失败"))?;
    let out = encoder.finish().map_err(|_| host_error("CRYPTO_FAILED", "压缩失败"))?;
    if out.len() > MAX_CRYPTO_BYTES {
        return Err(host_error("TOO_LARGE", "压缩结果超过上限"));
    }
    Ok(B64_STD.encode(out))
}

pub fn gunzip_base64(input: &[u8]) -> Result<String> {
    if input.len() > MAX_CRYPTO_BYTES {
        return Err(host_error("TOO_LARGE", "输入超过上限"));
    }
    let decoder = GzDecoder::new(input);
    let mut limited = decoder.take((MAX_CRYPTO_BYTES + 1) as u64);
    let mut out = Vec::new();
    limited.read_to_end(&mut out).map_err(|_| host_error("CRYPTO_FAILED", "解压失败"))?;
    if out.len() > MAX_CRYPTO_BYTES {
        return Err(host_error("TOO_LARGE", "解压结果超过上限"));
    }
    Ok(B64_STD.encode(out))
}

/// `{decrypt, cipher, key, iv, data, padding}`（key/iv/data 均为标准 Base64）。
pub fn aes(
    decrypt: bool,
    cipher: &str,
    key: &[u8],
    iv: &[u8],
    data: &[u8],
    padding: &str,
) -> Result<Vec<u8>> {
    if data.len() > MAX_CRYPTO_BYTES {
        return Err(host_error("TOO_LARGE", "输入超过上限"));
    }
    let pad_pkcs7 = match padding {
        "pkcs7" | "" => true,
        "none" => false,
        _ => return Err(host_error("INVALID_ARGUMENT", "不支持的填充方式")),
    };
    let cipher_name = cipher.to_ascii_lowercase();
    if iv.len() != 16 && cipher_name != "ecb" {
        return Err(host_error("INVALID_ARGUMENT", "IV 长度必须为 16 字节"));
    }
    macro_rules! run {
        ($aes:ty, $enc:ident, $dec:ident) => {{
            match (decrypt, cipher_name.as_str()) {
                (false, "cbc") => {
                    let mut buf = vec![0u8; data.len() + 16];
                    buf[..data.len()].copy_from_slice(data);
                    let out = if pad_pkcs7 {
                        <cbc::Encryptor<$aes> as KeyIvInit>::new_from_slices(key, iv)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .encrypt_padded_mut::<Pkcs7>(&mut buf, data.len())
                            .map_err(|_| host_error("CRYPTO_FAILED", "加密失败"))?
                            .len()
                    } else {
                        <cbc::Encryptor<$aes> as KeyIvInit>::new_from_slices(key, iv)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .encrypt_padded_mut::<aes::cipher::block_padding::NoPadding>(&mut buf, data.len())
                            .map_err(|_| host_error("CRYPTO_FAILED", "加密失败"))?
                            .len()
                    };
                    buf.truncate(out);
                    Ok(buf)
                }
                (true, "cbc") => {
                    let mut buf = data.to_vec();
                    let mut out = if pad_pkcs7 {
                        <cbc::Decryptor<$aes> as KeyIvInit>::new_from_slices(key, iv)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .decrypt_padded_mut::<Pkcs7>(&mut buf)
                            .map_err(|_| host_error("CRYPTO_FAILED", "解密失败（密钥或填充错误）"))?
                            .to_vec()
                    } else {
                        <cbc::Decryptor<$aes> as KeyIvInit>::new_from_slices(key, iv)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .decrypt_padded_mut::<aes::cipher::block_padding::NoPadding>(&mut buf)
                            .map_err(|_| host_error("CRYPTO_FAILED", "解密失败"))?
                            .to_vec()
                    };
                    out.shrink_to_fit();
                    Ok(out)
                }
                (false, "ecb") => {
                    let mut buf = vec![0u8; data.len() + 16];
                    buf[..data.len()].copy_from_slice(data);
                    let out = if pad_pkcs7 {
                        <ecb::Encryptor<$aes> as aes::cipher::KeyInit>::new_from_slice(key)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .encrypt_padded_mut::<Pkcs7>(&mut buf, data.len())
                            .map_err(|_| host_error("CRYPTO_FAILED", "加密失败"))?
                            .len()
                    } else {
                        <ecb::Encryptor<$aes> as aes::cipher::KeyInit>::new_from_slice(key)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .encrypt_padded_mut::<aes::cipher::block_padding::NoPadding>(&mut buf, data.len())
                            .map_err(|_| host_error("CRYPTO_FAILED", "加密失败"))?
                            .len()
                    };
                    buf.truncate(out);
                    Ok(buf)
                }
                (true, "ecb") => {
                    let mut buf = data.to_vec();
                    let out = if pad_pkcs7 {
                        <ecb::Decryptor<$aes> as aes::cipher::KeyInit>::new_from_slice(key)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .decrypt_padded_mut::<Pkcs7>(&mut buf)
                            .map_err(|_| host_error("CRYPTO_FAILED", "解密失败（密钥或填充错误）"))?
                            .to_vec()
                    } else {
                        <ecb::Decryptor<$aes> as aes::cipher::KeyInit>::new_from_slice(key)
                            .map_err(|_| host_error("INVALID_ARGUMENT", "密钥长度无效"))?
                            .decrypt_padded_mut::<aes::cipher::block_padding::NoPadding>(&mut buf)
                            .map_err(|_| host_error("CRYPTO_FAILED", "解密失败"))?
                            .to_vec()
                    };
                    Ok(out)
                }
                (_, "ctr") => {
                    let mut out = data.to_vec();
                    let mut stream = <ctr::Ctr128BE<$aes> as KeyIvInit>::new_from_slices(key, iv)
                        .map_err(|_| host_error("INVALID_ARGUMENT", "密钥或 IV 长度无效"))?;
                    stream.apply_keystream(&mut out);
                    Ok(out)
                }
                _ => Err(host_error("UNSUPPORTED", "不支持的 AES 模式")),
            }
        }};
    }
    let empty_iv = [0u8; 16];
    let iv = if cipher_name == "ecb" { &empty_iv[..] } else { iv };
    match key.len() {
        16 => run!(Aes128, encrypt, decrypt),
        24 => run!(Aes192, encrypt, decrypt),
        32 => run!(Aes256, encrypt, decrypt),
        _ => Err(host_error("INVALID_ARGUMENT", "AES 密钥长度必须为 16/24/32 字节")),
    }
}

pub fn decode_b64(text: &str) -> Result<Vec<u8>> {
    B64_STD
        .decode(text.trim())
        .map_err(|_| host_error("INVALID_ARGUMENT", "Base64 编码无效"))
}

pub fn encode_b64(bytes: &[u8]) -> String {
    B64_STD.encode(bytes)
}

fn host_error(code: &str, message: &str) -> MediaError {
    MediaError::Custom {
        code: code.to_string(),
        message: message.to_string(),
        retryable: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key() -> Zeroizing<[u8; KEY_LEN]> {
        let mut key = Zeroizing::new([0u8; KEY_LEN]);
        for (index, byte) in key.iter_mut().enumerate() {
            *byte = index as u8;
        }
        key
    }

    #[test]
    fn container_roundtrip_and_wrong_key() {
        let key = key();
        let original = b"dvplayer.registerSource({schema:1,id:\"test\"});";
        let sealed = seal_container(original, FormatCode::DvPlayerJs, b"", &key, Some([7u8; NONCE_LEN])).unwrap();
        assert!(looks_encrypted(&sealed));
        let opened = open_container(&sealed, &key).unwrap();
        assert_eq!(&opened.bytes[..], original);
        assert_eq!(opened.format, FormatCode::DvPlayerJs);
        assert!(opened.signature.is_empty());

        let b64 = URL_SAFE_NO_PAD.encode(&key[..]);
        let parsed = parse_key(&b64).unwrap();
        assert_eq!(&parsed[..], &key[..]);

        let mut other = Zeroizing::new([0u8; KEY_LEN]);
        other[0] = 1;
        let err = open_container(&sealed, &other).unwrap_err();
        assert!(err.to_string().contains("密钥不正确"));
    }

    #[test]
    fn container_detects_tamper_truncate_and_oversize() {
        let key = key();
        let sealed = seal_container(b"payload", FormatCode::Unknown, b"", &key, None).unwrap();
        let mut tampered = sealed.clone();
        tampered[HEADER_LEN] ^= 1;
        assert!(open_container(&tampered, &key).is_err());
        let truncated = &sealed[..sealed.len() - 1];
        assert!(open_container(truncated, &key).is_err());
        let mut long = sealed.clone();
        long.extend_from_slice(b"x");
        assert!(open_container(&long, &key).is_err());

        let big = vec![0u8; MAX_PLAIN_BYTES + 1];
        let err = open_container(&big, &key).unwrap_err();
        assert!(err.to_string().contains("上限") || err.to_string().contains("损坏"));
    }

    #[test]
    fn container_icon_roundtrip_and_bounds() {
        let key = key();
        let icon = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x00IEND\xaeB`\x82";
        let sealed = seal_container_with_icon(
            b"dv-icon-source",
            FormatCode::DvPlayerJs,
            b"",
            icon,
            &key,
            Some([0x44; NONCE_LEN]),
        )
        .unwrap();
        assert_eq!(sealed[5], CONTAINER_VERSION_WITH_ICON);
        assert_eq!(sealed[7], 0x02);
        let opened = open_container(&sealed, &key).unwrap();
        assert_eq!(&opened.bytes[..], b"dv-icon-source");
        assert_eq!(opened.icon, icon);
        assert!(opened.signature.is_empty());

        let too_big = vec![0u8; MAX_ICON_BYTES + 1];
        assert!(seal_container_with_icon(b"x", FormatCode::DvPlayerJs, b"", &too_big, &key, None).is_err());
    }

    #[test]
    fn container_v3_roundtrip_and_version_gate() {
        let key = key();
        let original = b"dvplayer.registerSource({schema:2,id:\"test\"});";
        let sealed = seal_container_v3(original, FormatCode::DvPlayerJs, b"", &key, Some([0x33; NONCE_LEN])).unwrap();
        assert_eq!(sealed[5], CONTAINER_VERSION_V3);
        let opened = open_container(&sealed, &key).unwrap();
        assert_eq!(&opened.bytes[..], original);
        assert!(opened.icon.is_empty());

        let icon = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x00IEND\xaeB`\x82";
        let with_icon = seal_container_with_icon_v3(original, FormatCode::DvPlayerJs, b"sig", icon, &key, Some([0x34; NONCE_LEN])).unwrap();
        assert_eq!(with_icon[5], CONTAINER_VERSION_V3);
        let opened = open_container(&with_icon, &key).unwrap();
        assert_eq!(&opened.bytes[..], original);
        assert_eq!(opened.icon, icon);
        assert_eq!(opened.signature, b"sig");

        let mut unsupported = sealed.clone();
        unsupported[5] = 4;
        assert!(open_container(&unsupported, &key).is_err());
    }

    #[test]
    fn container_fixed_vector_is_stable() {
        // 固定 nonce + 固定明文/密钥：锁定跨端格式（头、长度、AAD、标签）。
        // 修改任何字段都会改变这个向量，三个平台必须一致。
        let key = key();
        let sealed = seal_container(b"dv-vector-1", FormatCode::JsonOther, b"sig", &key, Some([0x5A; NONCE_LEN])).unwrap();
        let hex = sealed.iter().map(|b| format!("{b:02x}")).collect::<String>();
        assert_eq!(
            hex,
            "4456454e43010101160000005a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a\
             9062206e64aa36d247147017a9265682ebe300cc52dac54e799cf35e6153fb7827bbc0ba322f"
        );
        assert_eq!(sealed.len(), HEADER_LEN + 8 + b"dv-vector-1".len() + b"sig".len() + TAG_LEN);
        let opened = open_container(&sealed, &key).unwrap();
        assert_eq!(&opened.bytes[..], b"dv-vector-1");
        assert_eq!(opened.signature, b"sig");
    }

    #[test]
    fn host_crypto_matches_known_vectors() {
        assert_eq!(hash_base64("md5", b"").unwrap(), "1B2M2Y8AsgTpgAmY7PhCfg==");
        assert_eq!(hash_base64("sha256", b"abc").unwrap(), "ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=");
        assert_eq!(hash_base64("sha1", b"abc").unwrap(), "qZk+NkcGgWq6PiVxeFDCbJzQ2J0=");
        assert!(hash_base64("sha512", b"abc").unwrap().len() > 80);
        assert_eq!(random_base64(8).unwrap().len(), 12);

        let gz = gzip_base64(b"hello hello hello").unwrap();
        let raw = decode_b64(&gz).unwrap();
        assert_eq!(gunzip_base64(&raw).unwrap(), encode_b64(b"hello hello hello"));

        // NIST AES-CBC / CTR 基本往返
        let key = b"0123456789abcdef";
        let iv = b"abcdef0123456789";
        let cipher = aes(false, "cbc", key, iv, b"secret payload", "pkcs7").unwrap();
        assert_eq!(aes(true, "cbc", key, iv, &cipher, "pkcs7").unwrap(), b"secret payload");
        let ct = aes(false, "ctr", key, iv, b"secret payload", "none").unwrap();
        assert_eq!(aes(true, "ctr", key, iv, &ct, "none").unwrap(), b"secret payload");
        let ecb = aes(false, "ecb", key, b"", b"secret payload", "pkcs7").unwrap();
        assert_eq!(aes(true, "ecb", key, b"", &ecb, "pkcs7").unwrap(), b"secret payload");
        assert!(aes(false, "cbc", b"short", iv, b"x", "pkcs7").is_err());
    }
}
