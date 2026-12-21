//! 同步协议的数据格式：manifest、明文包与二进制信封 `DVPK`。
//!
//! 包内 `sections` 对核心是不透明 JSON，核心只依赖 `kind/rev/items/id/deleted`。
//! 所有远端输入都有上限与格式校验；解析失败统一映射成 `REMOTE_CORRUPT`，
//! 调用方据此停止写入，绝不拿坏数据覆盖远端。

use std::collections::BTreeMap;

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};

use super::crypto::{self, KdfParams, CHECK_LEN};
use super::{ErrorCode, SyncError};

pub const MANIFEST_FORMAT: &str = "dvplayer-sync";
pub const FORMAT_VERSION: u16 = 1;
pub const PACKAGE_SCHEMA: u32 = 1;
pub const MAX_MANIFEST_BYTES: usize = 64 * 1024;
pub const MAX_PACKAGE_BYTES: usize = 4 * 1024 * 1024;
pub const HARD_MAX_PACKAGE_BYTES: usize = 8 * 1024 * 1024;

pub const ENVELOPE_MAGIC: &[u8; 4] = b"DVPK";
pub const ENVELOPE_VERSION: u16 = 1;
pub const ENVELOPE_ALG_XCHACHA: u8 = 1;
/// magic(4) + version(2) + alg(1) + epoch(8)
pub const ENVELOPE_HEADER_LEN: usize = 15;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub format: String,
    pub version: u16,
    pub epoch: u64,
    pub kdf: KdfParams,
    pub cipher: String,
    /// HKDF(check) 的前 16 字节，base64。
    pub check: String,
    pub blob: String,
    pub blob_sha256: String,
    pub blob_size: u64,
}

impl Manifest {
    pub fn new(
        epoch: u64,
        kdf: KdfParams,
        check: &[u8; CHECK_LEN],
        blob_sha256: &str,
        blob_size: u64,
    ) -> Self {
        Self {
            format: MANIFEST_FORMAT.to_owned(),
            version: FORMAT_VERSION,
            epoch,
            kdf,
            cipher: "xchacha20poly1305".to_owned(),
            check: B64.encode(check),
            blob: blob_relative_path(blob_sha256),
            blob_sha256: blob_sha256.to_owned(),
            blob_size,
        }
    }

    pub fn check_bytes(&self) -> Result<[u8; CHECK_LEN], SyncError> {
        let bytes = B64
            .decode(self.check.as_bytes())
            .map_err(|_| SyncError::remote_corrupt("manifest check is not base64"))?;
        if bytes.len() != CHECK_LEN {
            return Err(SyncError::remote_corrupt("manifest check length"));
        }
        let mut out = [0u8; CHECK_LEN];
        out.copy_from_slice(&bytes);
        Ok(out)
    }

    pub fn validate(&self) -> Result<(), SyncError> {
        if self.format != MANIFEST_FORMAT {
            return Err(SyncError::remote_corrupt("manifest format"));
        }
        if self.version > FORMAT_VERSION {
            return Err(SyncError::new(
                ErrorCode::UnsupportedVersion,
                "远端同步数据来自更新版本的应用",
            ));
        }
        if self.version == 0 {
            return Err(SyncError::remote_corrupt("manifest version"));
        }
        if self.cipher != "xchacha20poly1305" {
            return Err(SyncError::remote_corrupt("unsupported cipher"));
        }
        self.kdf.validate()?;
        self.check_bytes()?;
        validate_blob_path(&self.blob)?;
        if self.blob_size == 0 || self.blob_size > HARD_MAX_PACKAGE_BYTES as u64 {
            return Err(SyncError::remote_corrupt("manifest blob size"));
        }
        if !is_sha256_hex(&self.blob_sha256) {
            return Err(SyncError::remote_corrupt("manifest blob hash"));
        }
        if self.blob != blob_relative_path(&self.blob_sha256) {
            return Err(SyncError::remote_corrupt("manifest blob pointer"));
        }
        Ok(())
    }

    pub fn to_json(&self) -> Vec<u8> {
        // Manifest 结构固定，序列化不会失败；真失败也只可能是内存错误。
        serde_json::to_vec(self).unwrap_or_default()
    }

    pub fn from_json(bytes: &[u8]) -> Result<Self, SyncError> {
        if bytes.is_empty() || bytes.len() > MAX_MANIFEST_BYTES {
            return Err(SyncError::remote_corrupt("manifest size"));
        }
        let manifest: Manifest = serde_json::from_slice(bytes)
            .map_err(|_| SyncError::remote_corrupt("manifest json"))?;
        manifest.validate()?;
        Ok(manifest)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct Writer {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub app_version: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct PlainPackage {
    pub schema: u32,
    pub epoch: u64,
    pub package_id: String,
    pub written_at_ms: i64,
    pub writer: Writer,
    pub sections: BTreeMap<String, Value>,
}

impl PlainPackage {
    pub fn new(
        epoch: u64,
        writer: Writer,
        written_at_ms: i64,
        sections: BTreeMap<String, Value>,
    ) -> Self {
        Self {
            schema: PACKAGE_SCHEMA,
            epoch,
            package_id: String::new(),
            written_at_ms,
            writer,
            sections,
        }
    }

    /// 明文包的字节。包内键顺序由 `serde_json::Map`（默认 BTreeMap）决定，
    /// 同一内容在任何设备上序列化结果一致，方便哈希与对拍。
    pub fn to_json(&self) -> Result<Vec<u8>, SyncError> {
        self.to_json_with_limit(MAX_PACKAGE_BYTES)
    }

    pub fn to_json_with_limit(&self, limit: usize) -> Result<Vec<u8>, SyncError> {
        let bytes = serde_json::to_vec(self).map_err(|_| SyncError::internal("package json"))?;
        if bytes.len() > limit {
            return Err(SyncError::too_large("同步包超过上限"));
        }
        Ok(bytes)
    }

    pub fn from_json(bytes: &[u8]) -> Result<Self, SyncError> {
        let package: PlainPackage = serde_json::from_slice(bytes)
            .map_err(|_| SyncError::remote_corrupt("package json"))?;
        package.validate()?;
        Ok(package)
    }

    /// `packageId` 是包内容的指纹（加密前的 JSON，`packageId` 置空后计算）。
    /// 不能让 packageId 等于密文哈希：那会形成「内容包含自身哈希」的循环。
    pub fn seal(&mut self) -> Result<(), SyncError> {
        self.seal_with_limit(MAX_PACKAGE_BYTES)
    }

    pub fn seal_with_limit(&mut self, limit: usize) -> Result<(), SyncError> {
        self.package_id.clear();
        let bytes = self.to_json_with_limit(limit)?;
        self.package_id = sha256_hex(&bytes);
        Ok(())
    }

    pub fn verify_id(&self) -> Result<(), SyncError> {
        if !is_sha256_hex(&self.package_id) {
            return Err(SyncError::remote_corrupt("package id"));
        }
        let mut copy = self.clone();
        copy.package_id.clear();
        let bytes = copy.to_json()?;
        if sha256_hex(&bytes) != self.package_id {
            return Err(SyncError::remote_corrupt("package id mismatch"));
        }
        Ok(())
    }

    pub fn validate(&self) -> Result<(), SyncError> {
        if self.schema > PACKAGE_SCHEMA {
            return Err(SyncError::new(
                ErrorCode::UnsupportedVersion,
                "同步包版本高于本应用支持的版本",
            ));
        }
        if self.schema == 0 {
            return Err(SyncError::remote_corrupt("package schema"));
        }
        if !self.package_id.is_empty() && !is_sha256_hex(&self.package_id) {
            return Err(SyncError::remote_corrupt("package id"));
        }
        if self.sections.len() > 256 {
            return Err(SyncError::remote_corrupt("too many sections"));
        }
        Ok(())
    }
}

#[derive(Clone, Debug)]
pub struct Envelope<'a> {
    pub version: u16,
    pub alg: u8,
    pub epoch: u64,
    pub nonce: [u8; crypto::NONCE_LEN],
    pub ciphertext: &'a [u8],
}

/// 拼二进制信封。AAD 就是返回值的前 15 字节。
pub fn encode_envelope(epoch: u64, nonce: &[u8; crypto::NONCE_LEN], ciphertext: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(ENVELOPE_HEADER_LEN + crypto::NONCE_LEN + ciphertext.len());
    out.extend_from_slice(ENVELOPE_MAGIC);
    out.extend_from_slice(&ENVELOPE_VERSION.to_le_bytes());
    out.push(ENVELOPE_ALG_XCHACHA);
    out.extend_from_slice(&epoch.to_le_bytes());
    out.extend_from_slice(nonce);
    out.extend_from_slice(ciphertext);
    out
}

pub fn header_aad(epoch: u64) -> [u8; ENVELOPE_HEADER_LEN] {
    let mut aad = [0u8; ENVELOPE_HEADER_LEN];
    aad[..4].copy_from_slice(ENVELOPE_MAGIC);
    aad[4..6].copy_from_slice(&ENVELOPE_VERSION.to_le_bytes());
    aad[6] = ENVELOPE_ALG_XCHACHA;
    aad[7..15].copy_from_slice(&epoch.to_le_bytes());
    aad
}

pub fn decode_envelope(bytes: &[u8]) -> Result<Envelope<'_>, SyncError> {
    if bytes.len() > HARD_MAX_PACKAGE_BYTES + ENVELOPE_HEADER_LEN + crypto::NONCE_LEN {
        return Err(SyncError::too_large("同步包超过硬上限"));
    }
    if bytes.len() < ENVELOPE_HEADER_LEN + crypto::NONCE_LEN + 16 {
        return Err(SyncError::remote_corrupt("package too short"));
    }
    if &bytes[..4] != ENVELOPE_MAGIC {
        return Err(SyncError::remote_corrupt("package magic"));
    }
    let version = u16::from_le_bytes([bytes[4], bytes[5]]);
    if version != ENVELOPE_VERSION {
        return Err(SyncError::new(
            ErrorCode::UnsupportedVersion,
            "同步包信封版本不受支持",
        ));
    }
    let alg = bytes[6];
    if alg != ENVELOPE_ALG_XCHACHA {
        return Err(SyncError::remote_corrupt("package algorithm"));
    }
    let mut epoch = [0u8; 8];
    epoch.copy_from_slice(&bytes[7..15]);
    let mut nonce = [0u8; crypto::NONCE_LEN];
    nonce.copy_from_slice(&bytes[15..15 + crypto::NONCE_LEN]);
    Ok(Envelope {
        version,
        alg,
        epoch: u64::from_le_bytes(epoch),
        nonce,
        ciphertext: &bytes[ENVELOPE_HEADER_LEN + crypto::NONCE_LEN..],
    })
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

pub fn is_sha256_hex(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
}

pub fn blob_relative_path(hash: &str) -> String {
    format!("blobs/{hash}.dvpkg")
}

pub fn validate_blob_path(path: &str) -> Result<(), SyncError> {
    if !path.starts_with("blobs/")
        || path.contains("..")
        || path.contains('\\')
        || path.contains("//")
        || path.len() > 128
    {
        return Err(SyncError::remote_corrupt("manifest blob path"));
    }
    let name = path.trim_start_matches("blobs/");
    let Some(hash) = name.strip_suffix(".dvpkg") else {
        return Err(SyncError::remote_corrupt("manifest blob path"));
    };
    if !is_sha256_hex(hash) {
        return Err(SyncError::remote_corrupt("manifest blob path"));
    }
    Ok(())
}

/// 规范化 JSON 字节（Map 按键排序）。
pub fn canonical_json(value: &Value) -> Vec<u8> {
    serde_json::to_vec(value).unwrap_or_else(|_| b"null".to_vec())
}

pub fn hash_json(value: &Value) -> String {
    sha256_hex(&canonical_json(value))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn kdf() -> KdfParams {
        KdfParams::new([3u8; crypto::SALT_LEN])
    }

    #[test]
    fn manifest_roundtrip_and_validation() {
        let manifest = Manifest::new(7, kdf(), &[9u8; CHECK_LEN], &"a".repeat(64), 1234);
        let bytes = manifest.to_json();
        assert!(bytes.len() <= MAX_MANIFEST_BYTES);
        let parsed = Manifest::from_json(&bytes).unwrap();
        assert_eq!(parsed.epoch, 7);
        assert_eq!(parsed.blob, format!("blobs/{}.dvpkg", "a".repeat(64)));
        assert_eq!(parsed.check_bytes().unwrap(), [9u8; CHECK_LEN]);

        // 版本更高 = 要求升级，而不是当成损坏。
        let mut newer = manifest.clone();
        newer.version = FORMAT_VERSION + 1;
        assert_eq!(
            newer.validate().unwrap_err().code,
            ErrorCode::UnsupportedVersion
        );

        let mut bad = manifest.clone();
        bad.blob = "../etc/passwd".into();
        assert_eq!(bad.validate().unwrap_err().code, ErrorCode::RemoteCorrupt);

        let mut bad = manifest.clone();
        bad.check = "not base64".into();
        assert_eq!(bad.validate().unwrap_err().code, ErrorCode::RemoteCorrupt);

        let mut bad = manifest;
        bad.blob_size = HARD_MAX_PACKAGE_BYTES as u64 + 1;
        assert_eq!(bad.validate().unwrap_err().code, ErrorCode::RemoteCorrupt);
    }

    #[test]
    fn envelope_binds_epoch_and_layout() {
        let nonce = [5u8; crypto::NONCE_LEN];
        let bytes = encode_envelope(42, &nonce, b"ciphertext-0123456789");
        assert_eq!(&bytes[..4], b"DVPK");
        let envelope = decode_envelope(&bytes).unwrap();
        assert_eq!(envelope.epoch, 42);
        assert_eq!(envelope.nonce, nonce);
        assert_eq!(envelope.ciphertext, b"ciphertext-0123456789");
        assert_eq!(&bytes[..ENVELOPE_HEADER_LEN], &header_aad(42)[..]);

        let mut wrong = bytes.clone();
        wrong[7] ^= 1; // 改 epoch
        let envelope = decode_envelope(&wrong).unwrap();
        assert_ne!(envelope.epoch, 42);

        assert_eq!(
            decode_envelope(b"nope").unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );
    }

    #[test]
    fn package_hashes_are_stable() {
        let mut sections = BTreeMap::new();
        sections.insert(
            "appearance".to_owned(),
            serde_json::json!({"kind":"value","rev":{"t":1,"c":0,"d":"aa"},"data":{"mode":"dark","accent":"amber"}}),
        );
        let package = PlainPackage::new(1, Writer::default(), 1, sections);
        let first = package.to_json().unwrap();
        let parsed = PlainPackage::from_json(&first).unwrap();
        let second = parsed.to_json().unwrap();
        assert_eq!(first, second);
        assert_eq!(sha256_hex(&first), sha256_hex(&second));
    }

    #[test]
    fn envelope_epoch_must_match_manifest_aad() {
        let keys = crypto::derive_keys(&KdfParams::new([5u8; crypto::SALT_LEN]), "package-epoch-test")
            .unwrap();
        let (nonce, ciphertext) = crypto::encrypt(&keys, &header_aad(7), b"payload").unwrap();
        let envelope = encode_envelope(7, &nonce, &ciphertext);
        let decoded = decode_envelope(&envelope).unwrap();
        assert_eq!(decoded.epoch, 7);
        // 把同一个 blob 挂到 epoch 8 的 manifest 上：AAD 不同，必须解不开。
        let wrong = crypto::decrypt(&keys, &header_aad(8), &decoded.nonce, decoded.ciphertext);
        assert_eq!(wrong.err().unwrap().code, ErrorCode::RemoteCorrupt);
        let right = crypto::decrypt(&keys, &header_aad(7), &decoded.nonce, decoded.ciphertext);
        assert_eq!(&right.unwrap()[..], b"payload");
    }
}
