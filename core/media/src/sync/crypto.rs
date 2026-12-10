//! 同步包的口令派生与整包加密。
//!
//! 口令不上传、不落盘：远端 manifest 只有 KDF 参数、盐和口令校验值。
//! 口令经 Argon2id 派生 32 字节主密钥，再用 HKDF-SHA256 分出加密键与校验键，
//! 包体用 XChaCha20-Poly1305 整体加密（24 字节随机 nonce、AAD 为信封头）。
//!
//! 远端 manifest 里的 KDF 参数完全由远端控制，必须限幅后再交给 Argon2，
//! 否则一个坏/恶意的 manifest 可以让设备分配 4 GiB 或跑几分钟。上限见
//! [`KDF_MAX_M_COST`] 等常量。

use argon2::{Algorithm, Argon2, Params, Version};
use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use hkdf::Hkdf;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use unicode_normalization::UnicodeNormalization;
use zeroize::Zeroizing;

use super::{ErrorCode, SyncError};

/// 口令 UTF-8 字节数下限。太短的口令在离线爆破下没有意义。
pub const MIN_PASSPHRASE_BYTES: usize = 8;
/// 口令 UTF-8 字节数上限。Argon2 本身不限长，限长是为了拒绝异常输入。
pub const MAX_PASSPHRASE_BYTES: usize = 256;

pub const ARGON2_VERSION: u32 = 19;
pub const DEFAULT_M_COST: u32 = 32 * 1024; // 32 MiB
pub const DEFAULT_T_COST: u32 = 3;
pub const DEFAULT_P_COST: u32 = 1;
pub const KEY_LEN: usize = 32;
pub const CHECK_LEN: usize = 16;
pub const SALT_LEN: usize = 16;
pub const NONCE_LEN: usize = 24;

/// 解密远端 manifest 时允许的最大内存（256 MiB）。比默认值高 8 倍，
/// 给未来提高参数留余量，又不会让低端设备被一个坏 manifest 打爆。
pub const KDF_MAX_M_COST: u32 = 256 * 1024;
pub const KDF_MAX_T_COST: u32 = 10;
pub const KDF_MAX_P_COST: u32 = 4;

const ENC_INFO: &[u8] = b"dvplayer-sync-v1:enc";
const CHECK_INFO: &[u8] = b"dvplayer-sync-v1:check";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct KdfParams {
    /// 目前只接受 `argon2id`。
    pub alg: String,
    /// Argon2 版本，固定 19（0x13）。
    pub v: u32,
    /// 内存，单位 KiB。
    #[serde(rename = "m")]
    pub m: u32,
    pub t: u32,
    pub p: u32,
    /// 16 字节随机盐，base64（标准字母表）。
    pub salt: String,
}

impl Default for KdfParams {
    fn default() -> Self {
        Self { alg: "argon2id".to_owned(), v: ARGON2_VERSION, m: 0, t: 0, p: 0, salt: String::new() }
    }
}

impl KdfParams {
    pub fn new(salt: [u8; SALT_LEN]) -> Self {
        Self {
            alg: "argon2id".to_owned(),
            v: ARGON2_VERSION,
            m: DEFAULT_M_COST,
            t: DEFAULT_T_COST,
            p: DEFAULT_P_COST,
            salt: B64.encode(salt),
        }
    }

    pub fn salt_bytes(&self) -> Result<[u8; SALT_LEN], SyncError> {
        let bytes = B64
            .decode(self.salt.as_bytes())
            .map_err(|_| SyncError::remote_corrupt("manifest salt is not base64"))?;
        if bytes.len() != SALT_LEN {
            return Err(SyncError::remote_corrupt("manifest salt length"));
        }
        let mut out = [0u8; SALT_LEN];
        out.copy_from_slice(&bytes);
        Ok(out)
    }

    /// 限幅检查。远端参数在交给 Argon2 之前必须过这一关。
    pub fn validate(&self) -> Result<(), SyncError> {
        if self.alg != "argon2id" {
            return Err(SyncError::remote_corrupt("unsupported kdf"));
        }
        if self.v != ARGON2_VERSION {
            return Err(SyncError::remote_corrupt("unsupported argon2 version"));
        }
        if self.p == 0 || self.p > KDF_MAX_P_COST {
            return Err(SyncError::remote_corrupt("kdf parallelism out of range"));
        }
        if self.t == 0 || self.t > KDF_MAX_T_COST {
            return Err(SyncError::remote_corrupt("kdf iterations out of range"));
        }
        // Argon2 要求 m >= 8 * p（KiB）。
        if self.m < 8 * self.p || self.m > KDF_MAX_M_COST {
            return Err(SyncError::remote_corrupt("kdf memory out of range"));
        }
        self.salt_bytes()?;
        Ok(())
    }
}

pub struct Keys {
    enc: Zeroizing<[u8; KEY_LEN]>,
    check: Zeroizing<[u8; CHECK_LEN]>,
    pub kdf: KdfParams,
}

impl std::fmt::Debug for Keys {
    /// 只显示 KDF 参数，绝不把密钥字节写进日志/crash 报告。
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("Keys")
            .field("kdf", &self.kdf)
            .field("key", &"[redacted]")
            .finish()
    }
}

impl Keys {
    /// 远端 manifest 的 `check` 是否匹配。比较走定长异或，不提前返回。
    pub fn check_matches(&self, expected: &[u8]) -> bool {
        constant_time_eq(&self.check[..], expected)
    }

    pub fn check_bytes(&self) -> &[u8; CHECK_LEN] {
        &self.check
    }
}

/// 口令 NFC 归一化并按 UTF-8 计长。长度不合规直接拒绝，不截断。
pub fn normalize_passphrase(passphrase: &str) -> Result<Zeroizing<String>, SyncError> {
    let mut normalized = String::with_capacity(passphrase.len());
    for ch in passphrase.nfc() {
        normalized.push(ch);
    }
    let bytes = normalized.len();
    if bytes < MIN_PASSPHRASE_BYTES {
        return Err(SyncError::new(
            ErrorCode::InvalidPassphrase,
            "同步口令至少 8 个字节",
        ));
    }
    if bytes > MAX_PASSPHRASE_BYTES {
        return Err(SyncError::new(
            ErrorCode::InvalidPassphrase,
            "同步口令过长",
        ));
    }
    Ok(Zeroizing::new(normalized))
}

/// 用 manifest 里的参数派生密钥。参数先限幅，口令先归一化。
pub fn derive_keys(params: &KdfParams, passphrase: &str) -> Result<Keys, SyncError> {
    params.validate()?;
    let passphrase = normalize_passphrase(passphrase)?;
    let salt = params.salt_bytes()?;

    let argon_params = Params::new(params.m, params.t, params.p, Some(KEY_LEN))
        .map_err(|_| SyncError::remote_corrupt("kdf params rejected"))?;
    let argon = Argon2::new(Algorithm::Argon2id, Version::V0x13, argon_params);
    let mut master = Zeroizing::new([0u8; KEY_LEN]);
    argon
        .hash_password_into(passphrase.as_bytes(), &salt, &mut master[..])
        .map_err(|_| SyncError::remote_corrupt("kdf failed"))?;

    let hk = Hkdf::<Sha256>::new(None, &master[..]);
    let mut enc = Zeroizing::new([0u8; KEY_LEN]);
    let mut check = Zeroizing::new([0u8; CHECK_LEN]);
    hk.expand(ENC_INFO, &mut enc[..])
        .map_err(|_| SyncError::internal("hkdf expand"))?;
    hk.expand(CHECK_INFO, &mut check[..])
        .map_err(|_| SyncError::internal("hkdf expand"))?;
    Ok(Keys { enc, check, kdf: params.clone() })
}

/// 用固定盐派生，供测试向量与跨端对拍使用。
pub fn derive_keys_with_salt(
    params: &KdfParams,
    passphrase: &str,
    salt: [u8; SALT_LEN],
) -> Result<Keys, SyncError> {
    let mut params = params.clone();
    params.salt = B64.encode(salt);
    derive_keys(&params, passphrase)
}

pub fn random_bytes<const N: usize>() -> Result<[u8; N], SyncError> {
    let mut out = [0u8; N];
    getrandom::fill(&mut out).map_err(|_| SyncError::internal("random source"))?;
    Ok(out)
}

pub fn random_salt() -> Result<[u8; SALT_LEN], SyncError> {
    random_bytes::<SALT_LEN>()
}

/// 加密整包：返回 24 字节 nonce 和密文（含 16 字节 Poly1305 tag）。
pub fn encrypt(
    keys: &Keys,
    aad: &[u8],
    plaintext: &[u8],
) -> Result<([u8; NONCE_LEN], Vec<u8>), SyncError> {
    let nonce = random_bytes::<NONCE_LEN>()?;
    let cipher = XChaCha20Poly1305::new((&*keys.enc).into());
    let ciphertext = cipher
        .encrypt(
            &XNonce::try_from(&nonce[..]).map_err(|_| SyncError::internal("nonce"))?,
            Payload { msg: plaintext, aad },
        )
        .map_err(|_| SyncError::internal("encrypt failed"))?;
    Ok((nonce, ciphertext))
}

pub fn decrypt(
    keys: &Keys,
    aad: &[u8],
    nonce: &[u8; NONCE_LEN],
    ciphertext: &[u8],
) -> Result<Zeroizing<Vec<u8>>, SyncError> {
    let cipher = XChaCha20Poly1305::new((&*keys.enc).into());
    let plaintext = cipher
        .decrypt(
            &XNonce::try_from(&nonce[..]).map_err(|_| SyncError::internal("nonce"))?,
            Payload { msg: ciphertext, aad },
        )
        .map_err(|_| SyncError::remote_corrupt("package authentication failed"))?;
    Ok(Zeroizing::new(plaintext))
}

/// 定长比较：不因第一个不同字节提前返回。
pub fn constant_time_eq(left: &[u8], right: &[u8]) -> bool {
    if left.len() != right.len() {
        return false;
    }
    let mut diff = 0u8;
    for (a, b) in left.iter().zip(right) {
        diff |= a ^ b;
    }
    diff == 0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sync::ErrorCode;

    fn fast_params() -> KdfParams {
        KdfParams {
            alg: "argon2id".into(),
            v: ARGON2_VERSION,
            m: 8 * 1024,
            t: 1,
            p: 1,
            salt: B64.encode([7u8; SALT_LEN]),
        }
    }

    #[test]
    fn passphrase_normalization_and_limits() {
        // é 的分解形式与预组合形式归一化后应一致。
        let composed = "caf\u{e9}-sync-pass";
        let decomposed = "cafe\u{301}-sync-pass";
        assert_eq!(
            normalize_passphrase(composed).unwrap().as_str(),
            normalize_passphrase(decomposed).unwrap().as_str()
        );

        assert_eq!(
            normalize_passphrase("short").unwrap_err().code,
            ErrorCode::InvalidPassphrase
        );
        let long = "x".repeat(MAX_PASSPHRASE_BYTES + 1);
        assert_eq!(
            normalize_passphrase(&long).unwrap_err().code,
            ErrorCode::InvalidPassphrase
        );
        // 正好 8 与 256 字节应通过。
        assert!(normalize_passphrase("12345678").is_ok());
        assert!(normalize_passphrase(&"x".repeat(MAX_PASSPHRASE_BYTES)).is_ok());
    }

    #[test]
    fn derive_is_deterministic_and_check_matches() {
        let params = fast_params();
        let first = derive_keys(&params, "correct horse battery").unwrap();
        let second = derive_keys(&params, "correct horse battery").unwrap();
        assert_eq!(first.enc[..], second.enc[..]);
        assert_eq!(first.check[..], second.check[..]);

        let wrong = derive_keys(&params, "another passphrase").unwrap();
        assert!(!wrong.check_matches(&first.check[..]));
        assert!(first.check_matches(&first.check[..]));
    }

    /// 固定盐 + 固定口令的测试向量。跨端实现必须得到同一串字节；
    /// 参数故意用 8 MiB/t=1，测试跑得动，同时覆盖 Argon2id 的实际实现。
    #[test]
    fn fixed_salt_vector() {
        let params = fast_params();
        let keys = derive_keys(&params, "dvplayer-sync-vector").unwrap();
        assert_eq!(
            hex(&keys.enc[..]),
            "d66a1330177988f6f9e7ee7a59f9706dad112e87c8c3aa4987c7b1506b082c4b"
        );
        assert_eq!(
            hex(&keys.check[..]),
            "1f99d461b02f8344a362809c15ae601b"
        );
    }

    #[test]
    fn encrypt_roundtrip_and_aad_binding() {
        let params = fast_params();
        let keys = derive_keys(&params, "correct horse battery").unwrap();
        let aad = b"header bytes";
        let (nonce, ciphertext) = encrypt(&keys, aad, b"hello sync").unwrap();
        let plain = decrypt(&keys, aad, &nonce, &ciphertext).unwrap();
        assert_eq!(&plain[..], b"hello sync");

        // 改一个字节、改 AAD、改 epoch 都不能解开。
        let mut tampered = ciphertext.clone();
        tampered[0] ^= 1;
        assert_eq!(
            decrypt(&keys, aad, &nonce, &tampered).unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );
        assert_eq!(
            decrypt(&keys, b"other aad", &nonce, &ciphertext).unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );
        assert_eq!(
            decrypt(&keys, aad, &[0u8; NONCE_LEN], &ciphertext).unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );
    }

    #[test]
    fn kdf_limits_reject_before_allocating() {
        let mut params = fast_params();
        params.m = KDF_MAX_M_COST + 1;
        assert_eq!(
            derive_keys(&params, "correct horse battery").unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );

        let mut params = fast_params();
        params.t = KDF_MAX_T_COST + 1;
        assert_eq!(
            derive_keys(&params, "correct horse battery").unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );

        let mut params = fast_params();
        params.p = KDF_MAX_P_COST + 1;
        assert_eq!(
            derive_keys(&params, "correct horse battery").unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );

        let mut params = fast_params();
        params.alg = "scrypt".into();
        assert_eq!(
            derive_keys(&params, "correct horse battery").unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );

        let mut params = fast_params();
        params.salt = B64.encode([0u8; 3]);
        assert_eq!(
            derive_keys(&params, "correct horse battery").unwrap_err().code,
            ErrorCode::RemoteCorrupt
        );
    }

    fn hex(bytes: &[u8]) -> String {
        let mut out = String::with_capacity(bytes.len() * 2);
        for byte in bytes {
            out.push_str(&format!("{byte:02x}"));
        }
        out
    }
}
