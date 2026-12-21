//! WebDAV 同步 v2：分域快照、命名空间密钥、低频退避与对象库。
//!
//! 与 v1 共存于独立远端目录 `sync/v2/`。通用域引擎只理解 JSON 分区和
//! `kind/rev/items` 合并；账号/播放进度/媒体库分别归入 core/watch/catalog 域。

use super::*;
use super::http::HttpClient;
use super::package::is_sha256_hex;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use hkdf::Hkdf;
use sha2::Digest;
use std::fs;

const V2_MANIFEST_REL: &str = "sync/v2/manifest.json";
const V2_BLOBS_DIR: &str = "sync/v2/blobs";
const V2_OBJECTS_DIR: &str = "sync/v2/objects";
const V2_STATE_FILE: &str = "state.json";
const V2_FORMAT: &str = "dvplayer-sync";
const V2_VERSION: u16 = 2;
const V2_DOMAIN_MAX: usize = 64 * 1024 * 1024;
const V2_DOMAIN_ENVELOPE_MAX: usize = 64 * 1024 * 1024;
const V2_CHUNK_TARGET: usize = 4 * 1024 * 1024;
const V2_PACKAGE_MAX: usize = 64 * 1024 * 1024;
const V2_OBJECT_MAX: usize = 8 * 1024 * 1024;
const V2_MAINTENANCE_GRACE_MS: i64 = 24 * 60 * 60 * 1000;
const V2_OBJECT_GRACE_MS: i64 = 30 * 24 * 60 * 60 * 1000;
/// 常规 v2 操作的单次请求预算：覆盖 64 块分片、对象批量和有限重试，
/// 仍保留对失控重试的上界。
const V2_OPERATION_REQUEST_BUDGET: usize = 256;
/// 旧 blob 找回是首次升级的一次性尽力尝试；独立预算，不占用同步请求额度。
const V2_RECOVERY_REQUEST_BUDGET: usize = 128;
/// 换口令需要逐对象重加密（2 请求/对象）并重写域/清单；单独放宽并预检上限，
/// 避免大对象库在中途耗尽预算后留下半轮换状态。
const V2_PASSPHRASE_REQUEST_BUDGET: usize = 16_384;
const V2_PASSPHRASE_MAX_OBJECTS: usize = 4_000;
const KEY_AAD: &[u8] = b"dvplayer-sync-v2:key";
const ENV_HEADER_LEN: usize = 16;
const DOMAIN_NAMES: [&str; 3] = ["core", "watch", "catalog"];

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct V2DomainChunk {
    sha256: String,
    size: u64,
}

fn chunk_rel(hash: &str) -> String {
    domain_blob_rel(hash)
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct V2DomainEntry {
    generation: u64,
    #[serde(default)]
    blob: String,
    #[serde(default)]
    sha256: String,
    #[serde(default)]
    size: u64,
    #[serde(default)]
    chunks: Vec<V2DomainChunk>,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct V2Manifest {
    format: String,
    version: u16,
    kdf: KdfParams,
    check: String,
    wrapped_key: String,
    domains: BTreeMap<String, V2DomainEntry>,
}

impl V2Manifest {
    fn validate(&self) -> Result<(), SyncError> {
        if self.format != V2_FORMAT || self.version != V2_VERSION {
            return Err(SyncError::new(ErrorCode::UnsupportedVersion, "远端同步数据版本不兼容"));
        }
        self.kdf.validate()?;
        decode_b64(&self.check, "manifest check")?;
        let wrapped = decode_b64(&self.wrapped_key, "manifest key")?;
        if wrapped.len() < crypto::NONCE_LEN + 16 || wrapped.len() > 256 {
            return Err(SyncError::remote_corrupt("manifest key length"));
        }
        for (name, entry) in &self.domains {
            if !DOMAIN_NAMES.contains(&name.as_str()) || entry.generation == 0 {
                return Err(SyncError::remote_corrupt("manifest domain"));
            }
            if !is_sha256_hex(&entry.sha256) {
                return Err(SyncError::remote_corrupt("manifest blob hash"));
            }
            if entry.size == 0 || entry.size > V2_DOMAIN_ENVELOPE_MAX as u64 {
                return Err(SyncError::remote_corrupt("manifest blob size"));
            }
            if entry.chunks.is_empty() {
                if entry.blob != domain_blob_rel(&entry.sha256) {
                    return Err(SyncError::remote_corrupt("manifest blob pointer"));
                }
            } else {
                if entry.chunks.len() > 64 || !entry.blob.is_empty() {
                    return Err(SyncError::remote_corrupt("manifest chunks"));
                }
                for chunk in &entry.chunks {
                    if !is_sha256_hex(&chunk.sha256)
                        || chunk.size == 0
                        || chunk.size > (V2_CHUNK_TARGET + 4096) as u64
                    {
                        return Err(SyncError::remote_corrupt("manifest chunk"));
                    }
                }
            }
        }
        Ok(())
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2RemoteState {
    base_url: String,
    username: String,
    allow_http: bool,
    allow_self_signed: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2DomainState {
    generation: u64,
    blob: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2Pending {
    package_id: String,
    sections: BTreeMap<String, SectionState>,
    domains: BTreeMap<String, V2DomainState>,
    manifest_sha256: String,
    etag: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2State {
    schema: u32,
    device_id: String,
    remote: V2RemoteState,
    etag_mode: String,
    last_manifest_sha256: String,
    last_epoch: u64,
    last_sync_at_ms: i64,
    last_result: String,
    backoff_until_ms: i64,
    consecutive_failures: u32,
    domains: BTreeMap<String, V2DomainState>,
    sections: BTreeMap<String, SectionState>,
    pending: Option<V2Pending>,
    #[serde(default)]
    last_maintenance_at_ms: i64,
}

struct V2Engine {
    data_dir: PathBuf,
    dir: PathBuf,
    state: V2State,
}

impl V2Engine {
    fn open(data_dir: &Path) -> Result<Self, SyncError> {
        let dir = data_dir.join("sync").join("v2");
        fs::create_dir_all(&dir).map_err(|_| SyncError::internal("无法创建同步目录"))?;
        let path = dir.join(V2_STATE_FILE);
        let mut dirty = false;
        let mut state = match fs::read(&path) {
            Ok(bytes) => match serde_json::from_slice(&bytes) {
                Ok(state) => state,
                Err(_) => {
                    dirty = true;
                    V2State::default()
                }
            },
            Err(error) => {
                if error.kind() == std::io::ErrorKind::NotFound {
                    dirty = true;
                }
                V2State::default()
            }
        };
        if state.schema == 0 {
            state.schema = 2;
            dirty = true;
        }
        if state.schema > 2 {
            return Err(SyncError::new(ErrorCode::UnsupportedVersion, "同步状态来自更新版本"));
        }
        if state.device_id.is_empty() {
            state.device_id = state::new_device_id();
            dirty = true;
        }
        let engine = Self { data_dir: data_dir.to_path_buf(), dir, state };
        if dirty {
            engine.persist()?;
        }
        Ok(engine)
    }

    fn persist(&self) -> Result<(), SyncError> {
        let bytes = serde_json::to_vec(&self.state).map_err(|_| SyncError::internal("状态序列化失败"))?;
        state::write_atomic(&self.dir.join(V2_STATE_FILE), &bytes)
    }

    fn last_path(&self) -> PathBuf {
        self.dir.join("last.dvpkg")
    }
    fn pending_path(&self) -> PathBuf {
        self.dir.join("pending.dvpkg")
    }

    fn clear_backoff(&mut self) {
        self.state.backoff_until_ms = 0;
        self.state.consecutive_failures = 0;
    }

    fn record_failure(&mut self, error: &SyncError, now: i64) {
        if !error.retryable {
            return;
        }
        if !matches!(error.code, ErrorCode::RateLimited | ErrorCode::Unreachable | ErrorCode::NoSpace) {
            return;
        }
        self.state.consecutive_failures = self.state.consecutive_failures.saturating_add(1);
        let exp = 60_000u64.saturating_mul(1u64 << (self.state.consecutive_failures.min(5) - 1));
        let delay = error.retry_after_ms.unwrap_or(exp).min(30 * 60_000);
        self.state.backoff_until_ms = now + delay as i64;
    }

    fn schedule(&self, now: i64, min_interval_ms: i64) -> Value {
        let retry_wait = (self.state.backoff_until_ms - now).max(0);
        let interval_wait = if min_interval_ms > 0 && self.state.last_sync_at_ms > 0 {
            (self.state.last_sync_at_ms.saturating_add(min_interval_ms) - now).max(0)
        } else {
            0
        };
        let wait = retry_wait.max(interval_wait);
        json!({
            "allowed": wait == 0,
            "retryAfterMs": wait,
            "nextAllowedAtMs": now.saturating_add(wait),
            "backoffUntilMs": self.state.backoff_until_ms,
            "lastSyncAtMs": self.state.last_sync_at_ms,
            "lastResult": self.state.last_result,
        })
    }
}

fn domain_of(name: &str) -> &'static str {
    match name {
        "history" | "watch" => "watch",
        "scrapes" | "catalog" | "cloudCatalog" => "catalog",
        _ => "core",
    }
}

fn domain_blob_rel(hash: &str) -> String {
    format!("{V2_BLOBS_DIR}/{hash}.dvpkg")
}

fn b64(bytes: &[u8]) -> String {
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine as _;
    B64.encode(bytes)
}

fn decode_b64(value: &str, label: &str) -> Result<Vec<u8>, SyncError> {
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine as _;
    B64.decode(value.as_bytes()).map_err(|_| SyncError::remote_corrupt(format!("{label} 无效")))
}

fn derive_subkey(namespace: &[u8; 32], label: &str) -> Result<[u8; 32], SyncError> {
    let hk = Hkdf::<sha2::Sha256>::new(None, namespace);
    let mut out = [0u8; 32];
    hk.expand(label.as_bytes(), &mut out).map_err(|_| SyncError::internal("hkdf"))?;
    Ok(out)
}

fn wrap_key(kek: &Keys, namespace: &[u8; 32]) -> Result<String, SyncError> {
    let (nonce, cipher) = crypto::encrypt(kek, KEY_AAD, namespace)?;
    let mut wrapped = Vec::with_capacity(crypto::NONCE_LEN + cipher.len());
    wrapped.extend_from_slice(&nonce);
    wrapped.extend_from_slice(&cipher);
    Ok(b64(&wrapped))
}

fn unwrap_key(kek: &Keys, wrapped: &str) -> Result<[u8; 32], SyncError> {
    let bytes = decode_b64(wrapped, "wrapped key")?;
    if bytes.len() < crypto::NONCE_LEN + 16 {
        return Err(SyncError::remote_corrupt("wrapped key 过短"));
    }
    let mut nonce = [0u8; crypto::NONCE_LEN];
    nonce.copy_from_slice(&bytes[..crypto::NONCE_LEN]);
    let plain = crypto::decrypt(kek, KEY_AAD, &nonce, &bytes[crypto::NONCE_LEN..])?;
    if plain.len() != 32 {
        return Err(SyncError::remote_corrupt("命名空间密钥长度"));
    }
    let mut out = [0u8; 32];
    out.copy_from_slice(&plain);
    Ok(out)
}

fn compress_plain(plain: &[u8]) -> Result<Vec<u8>, SyncError> {
    use flate2::write::DeflateEncoder;
    use flate2::Compression;
    use std::io::Write as _;
    let mut encoder = DeflateEncoder::new(Vec::new(), Compression::default());
    encoder.write_all(plain).map_err(|_| SyncError::internal("域压缩失败"))?;
    encoder.finish().map_err(|_| SyncError::internal("域压缩失败"))
}

fn decompress_plain(bytes: &[u8], limit: usize) -> Result<Vec<u8>, SyncError> {
    use flate2::read::DeflateDecoder;
    use std::io::Read as _;
    let mut decoder = DeflateDecoder::new(bytes);
    let mut out = Vec::new();
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let count = decoder.read(&mut buffer).map_err(|_| SyncError::remote_corrupt("域解压失败"))?;
        if count == 0 {
            break;
        }
        if out.len().saturating_add(count) > limit {
            return Err(SyncError::remote_corrupt("域解压后过大"));
        }
        out.extend_from_slice(&buffer[..count]);
    }
    Ok(out)
}

fn seal_domain(namespace: &[u8; 32], domain: &str, generation: u64, plain: &[u8]) -> Result<Vec<u8>, SyncError> {
    if plain.len() > V2_DOMAIN_MAX {
        return Err(SyncError::new(ErrorCode::TooLarge, "同步域数据超过上限"));
    }
    let compressed = compress_plain(plain)?;
    let payload = if compressed.len() < plain.len() { compressed.as_slice() } else { plain };
    let codec = if compressed.len() < plain.len() { 2 } else { 1 };
    let key = derive_subkey(namespace, &format!("dvplayer-sync-v2:domain:{domain}"))?;
    let mut nonce = [0u8; crypto::NONCE_LEN];
    getrandom::fill(&mut nonce).map_err(|_| SyncError::internal("random"))?;
    let header = domain_header(generation, codec);
    let mut aad = header.to_vec();
    aad.extend_from_slice(domain.as_bytes());
    let cipher = XChaCha20Poly1305::new((&key).into())
        .encrypt(&XNonce::try_from(&nonce[..]).map_err(|_| SyncError::internal("nonce"))?, Payload { msg: payload, aad: &aad })
        .map_err(|_| SyncError::internal("加密失败"))?;
    let mut out = Vec::with_capacity(ENV_HEADER_LEN + crypto::NONCE_LEN + cipher.len());
    out.extend_from_slice(&header);
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&cipher);
    if out.len() > V2_DOMAIN_ENVELOPE_MAX {
        return Err(SyncError::new(ErrorCode::TooLarge, "同步域数据压缩后仍超过上限"));
    }
    Ok(out)
}

fn open_domain(namespace: &[u8; 32], domain: &str, bytes: &[u8]) -> Result<(u64, Vec<u8>), SyncError> {
    if bytes.len() <= ENV_HEADER_LEN + crypto::NONCE_LEN || &bytes[..4] != b"DVP2" {
        return Err(SyncError::remote_corrupt("域信封格式"));
    }
    let header = &bytes[..ENV_HEADER_LEN];
    let generation = u64::from_le_bytes(header[8..16].try_into().map_err(|_| SyncError::remote_corrupt("域版本"))?);
    let codec = header[6];
    let mut aad = header.to_vec();
    aad.extend_from_slice(domain.as_bytes());
    let key = derive_subkey(namespace, &format!("dvplayer-sync-v2:domain:{domain}"))?;
    let mut nonce = [0u8; crypto::NONCE_LEN];
    nonce.copy_from_slice(&bytes[ENV_HEADER_LEN..ENV_HEADER_LEN + crypto::NONCE_LEN]);
    let plain = XChaCha20Poly1305::new((&key).into())
        .decrypt(&XNonce::try_from(&nonce[..]).map_err(|_| SyncError::internal("nonce"))?,
                  Payload { msg: &bytes[ENV_HEADER_LEN + crypto::NONCE_LEN..], aad: &aad })
        .map_err(|_| SyncError::remote_corrupt("域认证失败"))?;
    let plain = match codec {
        1 => plain,
        2 => decompress_plain(&plain, V2_DOMAIN_MAX)?,
        _ => return Err(SyncError::remote_corrupt("域压缩方式无效")),
    };
    Ok((generation, plain))
}

fn domain_header(generation: u64, codec: u8) -> [u8; ENV_HEADER_LEN] {
    let mut header = [0u8; ENV_HEADER_LEN];
    header[..4].copy_from_slice(b"DVP2");
    header[4..6].copy_from_slice(&V2_VERSION.to_le_bytes());
    header[6] = codec;
    header[8..16].copy_from_slice(&generation.to_le_bytes());
    header
}

fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut block = [0u8; 64];
    if key.len() > 64 {
        let hash = sha2::Sha256::digest(key);
        block[..32].copy_from_slice(&hash);
    } else {
        block[..key.len()].copy_from_slice(key);
    }
    let mut inner = sha2::Sha256::new();
    inner.update(block.iter().map(|b| b ^ 0x36).collect::<Vec<_>>());
    inner.update(data);
    let inner = inner.finalize();
    let mut outer = sha2::Sha256::new();
    outer.update(block.iter().map(|b| b ^ 0x5c).collect::<Vec<_>>());
    outer.update(inner);
    outer.finalize().into()
}

pub(crate) fn object_id(namespace: &[u8; 32], plaintext: &[u8]) -> String {
    let digest = sha2::Sha256::digest(plaintext);
    hex_bytes(&hmac_sha256(namespace, &digest))
}

fn seal_object(namespace: &[u8; 32], id: &str, plaintext: &[u8]) -> Result<Vec<u8>, SyncError> {
    if plaintext.is_empty() || plaintext.len() > V2_OBJECT_MAX {
        return Err(SyncError::new(ErrorCode::TooLarge, "图片对象超过上限"));
    }
    let key = derive_subkey(namespace, &format!("dvplayer-sync-v2:object:{id}"))?;
    let mut nonce = [0u8; crypto::NONCE_LEN];
    getrandom::fill(&mut nonce).map_err(|_| SyncError::internal("random"))?;
    let mut header = [0u8; ENV_HEADER_LEN];
    header[..4].copy_from_slice(b"DVP2");
    header[4..6].copy_from_slice(&V2_VERSION.to_le_bytes());
    header[6] = 2;
    let mut aad = header.to_vec();
    aad.extend_from_slice(id.as_bytes());
    let cipher = XChaCha20Poly1305::new((&key).into())
        .encrypt(&XNonce::try_from(&nonce[..]).map_err(|_| SyncError::internal("nonce"))?, Payload { msg: plaintext, aad: &aad })
        .map_err(|_| SyncError::internal("对象加密失败"))?;
    let mut out = Vec::with_capacity(ENV_HEADER_LEN + crypto::NONCE_LEN + cipher.len());
    out.extend_from_slice(&header);
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&cipher);
    Ok(out)
}

fn open_object(namespace: &[u8; 32], id: &str, bytes: &[u8]) -> Result<Vec<u8>, SyncError> {
    if bytes.len() <= ENV_HEADER_LEN + crypto::NONCE_LEN || &bytes[..4] != b"DVP2" || bytes[6] != 2 {
        return Err(SyncError::remote_corrupt("对象信封格式"));
    }
    let header = &bytes[..ENV_HEADER_LEN];
    let mut aad = header.to_vec();
    aad.extend_from_slice(id.as_bytes());
    let key = derive_subkey(namespace, &format!("dvplayer-sync-v2:object:{id}"))?;
    let mut nonce = [0u8; crypto::NONCE_LEN];
    nonce.copy_from_slice(&bytes[ENV_HEADER_LEN..ENV_HEADER_LEN + crypto::NONCE_LEN]);
    let plain = XChaCha20Poly1305::new((&key).into())
        .decrypt(&XNonce::try_from(&nonce[..]).map_err(|_| SyncError::internal("nonce"))?,
                  Payload { msg: &bytes[ENV_HEADER_LEN + crypto::NONCE_LEN..], aad: &aad })
        .map_err(|_| SyncError::remote_corrupt("对象认证失败"))?;
    if plain.len() > V2_OBJECT_MAX {
        return Err(SyncError::new(ErrorCode::TooLarge, "对象过大"));
    }
    Ok(plain)
}

fn hex_bytes(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        use std::fmt::Write as _;
        let _ = write!(out, "{byte:02x}");
    }
    out
}

fn v2_client(
    remote: &V2RemoteState,
    password: &str,
    etag_mode: &str,
    allow_http: bool,
    allow_self_signed: bool,
    attempts: usize,
) -> Result<WebDavClient, SyncError> {
    v2_client_budget(remote, password, etag_mode, allow_http, allow_self_signed, attempts, V2_OPERATION_REQUEST_BUDGET)
}

fn v2_client_budget(
    remote: &V2RemoteState,
    password: &str,
    etag_mode: &str,
    allow_http: bool,
    allow_self_signed: bool,
    attempts: usize,
    budget: usize,
) -> Result<WebDavClient, SyncError> {
    let base_url = if remote.base_url.is_empty() { return Err(SyncError::not_configured("未配置 WebDAV 地址")); } else { &remote.base_url };
    let base = WebDavClient::normalize_base(base_url, allow_http)?;
    let auth = BasicAuth::new(&remote.username, password);
    let http_client = HttpClient::with_timeouts(
        allow_self_signed,
        std::time::Duration::from_secs(10),
        std::time::Duration::from_secs(30),
        http::RetryPolicy { attempts: attempts.max(2), base_delay_ms: 400, max_delay_ms: 5_000 },
    )?;
    Ok(WebDavClient::with_client(base, auth, EtagMode::from_str(etag_mode), http_client, http::RequestBudget::new(budget)))
}

fn open_remote_keys(
    client: &mut WebDavClient,
    passphrase: &str,
) -> Result<(Keys, [u8; 32], V2Manifest, webdav::GetFile), SyncError> {
    let file = client
        .get_optional(V2_MANIFEST_REL, MAX_MANIFEST_BYTES)?
        .ok_or_else(|| SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"))?;
    let manifest: V2Manifest = serde_json::from_slice(&file.body)
        .map_err(|_| SyncError::remote_corrupt("v2 manifest 无效"))?;
    manifest.validate()?;
    let keys = crypto::derive_keys(&manifest.kdf, passphrase)?;
    if !keys.check_matches(&decode_b64(&manifest.check, "check")?) {
        return Err(SyncError::new(ErrorCode::WrongPassphrase, "同步口令不正确"));
    }
    let namespace = unwrap_key(&keys, &manifest.wrapped_key)?;
    Ok((keys, namespace, manifest, file))
}

fn collect_object_ids(value: &Value, out: &mut std::collections::BTreeSet<String>) {
    match value {
        Value::Object(map) => {
            for (key, child) in map {
                if key.ends_with("Object") {
                    if let Some(id) = child.get("objectId").and_then(Value::as_str) {
                        if id.len() == 64 && is_sha256_hex(id) {
                            out.insert(id.to_owned());
                        }
                    }
                }
                collect_object_ids(child, out);
            }
        }
        Value::Array(items) => items.iter().for_each(|item| collect_object_ids(item, out)),
        Value::String(text) if text.trim_start().starts_with('{') => {
            if let Ok(parsed) = serde_json::from_str::<Value>(text) {
                collect_object_ids(&parsed, out);
            }
        }
        _ => {}
    }
}

fn parse_http_date_ms(text: &str) -> Option<i64> {
    let parsed = time::OffsetDateTime::parse(
        text,
        &time::format_description::well_known::Rfc2822,
    )
    .ok()?;
    parsed.unix_timestamp_nanos().checked_div(1_000_000).and_then(|value| i64::try_from(value).ok())
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2SyncRequest {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    device: DeviceInput,
    mode: String,
    first_sync: String,
    sections: BTreeMap<String, Value>,
    supported_keys: BTreeMap<String, Vec<String>>,
    clocks: BTreeMap<String, Rev>,
    degraded: Vec<String>,
    enabled_sections: Vec<String>,
    #[serde(default)]
    reset_sections: Vec<String>,
    #[serde(default)]
    manual: bool,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2CommitPayload {
    package_id: String,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2SchedulePayload {
    #[serde(default)]
    now_ms: Option<i64>,
    #[serde(default)]
    min_interval_ms: Option<i64>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2ObjectPutPayload {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    items: Vec<String>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2ObjectGetPayload {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    ids: Vec<String>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2ObjectFlushPayload {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    #[serde(default)]
    max_items: Option<usize>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2ObjectCachePayload {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    object_id: String,
    #[serde(default)]
    max_bytes: Option<u64>,
    #[serde(default)]
    refresh: bool,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2PassphraseChangePayload {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    new_passphrase: Zeroizing<String>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct V2MaintainPayload {
    remote: RemoteInput,
    passphrase: Zeroizing<String>,
    #[serde(default)]
    now_ms: Option<i64>,
    #[serde(default)]
    if_due: bool,
    #[serde(default)]
    skip_objects: bool,
}

struct DomainSnapshot {
    generation: u64,
    sections: BTreeMap<String, Section>,
    blob: String,
}

fn resolve_v2_remote(state: &V2Engine, input: &RemoteInput) -> V2RemoteState {
    V2RemoteState {
        base_url: if input.base_url.trim().is_empty() { state.state.remote.base_url.clone() } else { input.base_url.trim().to_owned() },
        username: if input.username.is_empty() { state.state.remote.username.clone() } else { input.username.clone() },
        allow_http: input.allow_http.unwrap_or(state.state.remote.allow_http),
        allow_self_signed: input.allow_self_signed.unwrap_or(state.state.remote.allow_self_signed),
    }
}

fn decrypt_last(engine: &V2Engine, keys: &Keys) -> Option<BTreeMap<String, Section>> {
    let bytes = fs::read(engine.last_path()).ok()?;
    let envelope = decode_envelope(&bytes).ok()?;
    let plain = crypto::decrypt(keys, &header_aad(envelope.epoch), &envelope.nonce, envelope.ciphertext).ok()?;
    let package = PlainPackage::from_json(&plain).ok()?;
    Some(sections_from_package(&package))
}

fn decrypt_v1_last(data_dir: &Path, keys: &Keys) -> Option<BTreeMap<String, Section>> {
    let bytes = fs::read(data_dir.join("sync").join("last.dvpkg")).ok()?;
    let envelope = decode_envelope(&bytes).ok()?;
    let plain = crypto::decrypt(keys, &header_aad(envelope.epoch), &envelope.nonce, envelope.ciphertext).ok()?;
    let package = PlainPackage::from_json(&plain).ok()?;
    Some(sections_from_package(&package))
}

fn read_domain(
    client: &mut WebDavClient,
    namespace: &[u8; 32],
    name: &str,
    entry: &V2DomainEntry,
) -> Result<DomainSnapshot, SyncError> {
    let body = if entry.chunks.is_empty() {
        client.get(&domain_blob_rel(&entry.sha256), V2_DOMAIN_MAX + 4096)?.body
    } else {
        let mut body = Vec::new();
        for chunk in &entry.chunks {
            let file = client.get(&chunk_rel(&chunk.sha256), V2_CHUNK_TARGET + 4096)?;
            if sha256_hex(&file.body) != chunk.sha256 || file.body.len() as u64 != chunk.size {
                return Err(SyncError::remote_corrupt("域分块校验失败"));
            }
            if body.len().saturating_add(file.body.len()) > V2_DOMAIN_ENVELOPE_MAX {
                return Err(SyncError::remote_corrupt("域分块总大小过大"));
            }
            body.extend_from_slice(&file.body);
        }
        body
    };
    if sha256_hex(&body) != entry.sha256 || body.len() as u64 != entry.size {
        return Err(SyncError::remote_corrupt("域 blob 校验失败"));
    }
    let (generation, plain) = open_domain(namespace, name, &body)?;
    if generation != entry.generation {
        return Err(SyncError::remote_corrupt("域版本不一致"));
    }
    let value: Value = serde_json::from_slice(&plain).map_err(|_| SyncError::remote_corrupt("域内容无效"))?;
    let sections_obj = value.get("sections").and_then(Value::as_object).ok_or_else(|| SyncError::remote_corrupt("域缺少分区"))?;
    let mut sections = BTreeMap::new();
    for (section_name, section_value) in sections_obj {
        sections.insert(section_name.clone(), Section::from_json(section_value));
    }
    Ok(DomainSnapshot { generation, sections, blob: entry.sha256.clone() })
}

fn section_max_rev(section: &Section) -> Rev {
    let mut max = section.rev.clone();
    for item in section.items.values() {
        if item.rev > max {
            max = item.rev.clone();
        }
    }
    max
}

fn live_cloud_auth_items(section: &Section) -> usize {
    section
        .items
        .values()
        .filter(|item| !item.deleted && item.data.is_some())
        .count()
}

/// 旧版本误把空 cloudAuth 合并成墓碑后，当前分区只剩删除条目。维护清理有
/// 宽限期，旧域 blob 仍可能在远端；首次升级重置时尝试用同一命名空间密钥把
/// 最近一个含 live 网盘登录态的旧 core blob 找回来，成功则交给正常合并流程
/// 用新的 HLC 覆盖墓碑。失败静默返回，不影响正常同步。
fn recover_cloud_auth_from_old_blobs(
    client: &mut WebDavClient,
    namespace: &[u8; 32],
    manifest: &V2Manifest,
) -> Option<Section> {
    let mut referenced = std::collections::BTreeSet::new();
    for entry in manifest.domains.values() {
        if entry.chunks.is_empty() {
            referenced.insert(entry.sha256.clone());
        } else {
            for chunk in &entry.chunks {
                referenced.insert(chunk.sha256.clone());
            }
        }
    }
    let listing = client.propfind(V2_BLOBS_DIR, 1).ok()?;
    // 旧的非当前 blob 没有域名字段，只能逐个解密验证。按修改时间从新到旧
    // 扫描，找到第一个含 live cloudAuth 的 core 快照就停止；超过独立预算或
    // 任意读取失败都只是放弃找回，不把同步本身判失败。
    let mut candidates: Vec<(i64, String)> = Vec::new();
    for entry in listing.entries {
        let path = entry.href.split('?').next().unwrap_or("");
        let name = path.rsplit('/').next().unwrap_or("");
        let Some(hash) = name.strip_suffix(".dvpkg") else { continue };
        if !is_sha256_hex(hash) || referenced.contains(hash) {
            continue;
        }
        if entry.size.is_some_and(|size| size > V2_CHUNK_TARGET as u64) {
            continue;
        }
        let modified = entry
            .modified
            .as_deref()
            .and_then(parse_http_date_ms)
            .unwrap_or(0);
        candidates.push((modified, hash.to_owned()));
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0));
    for (_, hash) in candidates {
        if client.budget_mut().remaining() == 0 {
            break;
        }
        let Ok(file) = client.get(&domain_blob_rel(&hash), V2_CHUNK_TARGET + 4096) else {
            continue;
        };
        if file.body.len() > V2_CHUNK_TARGET || sha256_hex(&file.body) != hash {
            continue;
        }
        let Ok((_generation, plain)) = open_domain(namespace, "core", &file.body) else {
            continue;
        };
        let Ok(value) = serde_json::from_slice::<Value>(&plain) else { continue };
        let Some(section_value) = value
            .get("sections")
            .and_then(Value::as_object)
            .and_then(|sections| sections.get("cloudAuth"))
        else {
            continue;
        };
        let section = Section::from_json(section_value);
        if live_cloud_auth_items(&section) > 0 {
            return Some(section);
        }
    }
    None
}

fn sync_once(engine: &mut V2Engine, request: &V2SyncRequest, now: i64) -> Result<SyncOutcome, SyncError> {
    // 退避只约束自动同步；用户点「立即同步」必须立即真正发请求。
    if !request.manual && engine.state.backoff_until_ms > now {
        let wait = (engine.state.backoff_until_ms - now) as u64;
        let mut error = SyncError::new(ErrorCode::RateLimited, "同步过于频繁，请稍后再试");
        error.retry_after_ms = Some(wait);
        return Err(error);
    }
    let remote = resolve_v2_remote(engine, &request.remote);
    let allow_http = remote.allow_http;
    let allow_self = remote.allow_self_signed;
    let mut client = v2_client(&remote, &request.remote.password, &engine.state.etag_mode, allow_http, allow_self, 1)?;
    let mut enabled = enabled_set(&request.enabled_sections);
    let reset_sections: std::collections::BTreeSet<String> = request
        .reset_sections
        .iter()
        .map(|name| name.trim().to_owned())
        .filter(|name| !name.is_empty())
        .collect();
    let is_reset = |name: &str| reset_sections.contains(name);
    let mut local_sections_input = request.sections.clone();
    let catalog_selected = enabled
        .as_ref()
        .is_none_or(|set| set.contains("scrapes") || set.contains("cloudCatalog"));
    let watch_selected = enabled
        .as_ref()
        .is_none_or(|set| set.contains("history") || set.contains("watch"));
    if watch_selected {
        let section = watch::export_section(&engine.data_dir)?;
        local_sections_input.insert("watch".to_owned(), section);
        if let Some(set) = &mut enabled {
            set.insert("watch".to_owned());
        }
    }
    let mut warnings = Vec::new();

    let manifest_file = client.get_optional(V2_MANIFEST_REL, MAX_MANIFEST_BYTES)?;
    let (keys, namespace, remote_manifest, mut v1_sections, v1_baseline) = match manifest_file {
        Some(file) => {
            if request.mode == "init" {
                return Err(SyncError::new(ErrorCode::RemoteExists, "远端已有同步数据"));
            }
            let manifest = serde_json::from_slice::<V2Manifest>(&file.body)
                .map_err(|_| SyncError::remote_corrupt("v2 manifest 无效"))?;
            manifest.validate()?;
            let keys = crypto::derive_keys(&manifest.kdf, &request.passphrase)?;
            let check = decode_b64(&manifest.check, "check")?;
            if !keys.check_matches(&check) {
                return Err(SyncError::new(ErrorCode::WrongPassphrase, "同步口令不正确，远端数据没有被修改"));
            }
            let namespace = unwrap_key(&keys, &manifest.wrapped_key)?;
            (keys, namespace, Some((manifest, file.etag, sha256_hex(&file.body))), None, None)
        }
        None => {
            if request.mode == "pull" {
                return Err(SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"));
            }
            if !engine.state.domains.is_empty() && !matches!(request.mode.as_str(), "init" | "push") {
                return Err(SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不见了"));
            }
            let kdf = KdfParams::new(crypto::random_salt()?);
            let keys = crypto::derive_keys(&kdf, &request.passphrase)?;
            let namespace = crypto::random_bytes::<32>()?;
            // 读取旧 v1 远端并在新 v2 目录首次建立时做一次兼容迁移；
            // v1 文件保持原样，旧客户端仍能回退，不做原地改写。
            let (migrated, baseline_local) = match client.get_optional(super::webdav::MANIFEST_REL, MAX_MANIFEST_BYTES)? {
                Some(v1_file) => {
                    let v1_manifest: Manifest = serde_json::from_slice(&v1_file.body)
                        .map_err(|_| SyncError::remote_corrupt("v1 manifest 无效"))?;
                    v1_manifest.validate()?;
                    let v1_keys = crypto::derive_keys(&v1_manifest.kdf, &request.passphrase)?;
                    let check = decode_b64(&v1_manifest.check, "v1 check")?;
                    if !v1_keys.check_matches(&check) {
                        return Err(SyncError::new(ErrorCode::WrongPassphrase, "同步口令不正确，远端数据没有被修改"));
                    }
                    let snapshot = read_remote_snapshot(&mut client, &v1_keys, &v1_file, v1_manifest)?;
                    (
                        Some(sections_from_package(&snapshot.package)),
                        decrypt_v1_last(&engine.data_dir, &v1_keys),
                    )
                }
                None => (None, None),
            };
            (keys, namespace, None, migrated, baseline_local)
        }
    };

    if let Some((manifest, _, _)) = &remote_manifest {
        if request.mode == "auto" && manifest.domains.is_empty() {
            // 空清单没有意义，按破坏处理。
            return Err(SyncError::remote_corrupt("manifest 没有域"));
        }
        // 远端回退保护：不得把已同步设备用旧 manifest 覆盖。
        for (name, known) in &engine.state.domains {
            if known.generation == 0 {
                continue;
            }
            let Some(entry) = manifest.domains.get(name) else {
                return Err(SyncError::new(ErrorCode::RemoteRollback, "远端同步数据版本回退"));
            };
            if entry.generation < known.generation {
                return Err(SyncError::new(ErrorCode::RemoteRollback, "远端同步数据版本回退"));
            }
        }
    }

    let catalog_dirty_at_start = if catalog_selected {
        catalog_sync::dirty_snapshot(&engine.data_dir)
    } else {
        None
    };
    if catalog_selected {
        let id_for = |bytes: &[u8]| object_id(&namespace, bytes);
        if let Some(snapshot) = catalog_sync::export_with(&engine.data_dir, Some(&id_for))? {
            local_sections_input.insert("cloudCatalog".to_owned(), snapshot);
        }
        // 新设备没有本地媒体库数据库时也必须启用 cloudCatalog，否则远端快照
        // 会被当成未勾选分区留在 remote_disabled，noChanges 路径永远不会应用它。
        if let Some(set) = &mut enabled {
            set.insert("cloudCatalog".to_owned());
        }
    }

    let baseline = decrypt_last(engine, &keys).or_else(|| v1_baseline.clone());
    if let Some(local_baseline) = &v1_baseline {
        if decrypt_last(engine, &keys).is_none() {
            engine.state.sections = section_states(local_baseline);
        }
    }
    let baseline_sections = baseline.clone().unwrap_or_default();
    let mut remote_sections_all = match &remote_manifest {
        Some((manifest, _, _)) => {
            let mut all = BTreeMap::new();
            for name in DOMAIN_NAMES {
                let entry = match manifest.domains.get(name) {
                    Some(entry) => entry,
                    None => continue,
                };
                let cached = engine.state.domains.get(name)
                    .is_some_and(|known| known.generation == entry.generation && known.blob == entry.sha256);
                if cached && baseline.is_some() {
                    let snap = DomainSnapshot {
                        generation: entry.generation,
                        sections: baseline_sections.iter().filter(|(section, _)| domain_of(section) == name).map(|(k, v)| (k.clone(), v.clone())).collect(),
                        blob: entry.sha256.clone(),
                    };
                    all.insert(name.to_string(), snap);
                } else {
                    let snap = read_domain(&mut client, &namespace, name, entry)?;
                    all.insert(name.to_string(), snap);
                }
            }
            all
        }
        None => BTreeMap::new(),
    };
    if let Some(v1) = v1_sections.take() {
        for domain in DOMAIN_NAMES {
            let sections: BTreeMap<String, Section> = v1.iter()
                .filter(|(name, _)| domain_of(name) == domain)
                .map(|(name, section)| (name.clone(), section.clone()))
                .collect();
            if !sections.is_empty() {
                remote_sections_all.insert(domain.to_owned(), DomainSnapshot {
                    generation: 0,
                    sections,
                    blob: String::new(),
                });
            }
        }
    }

    if reset_sections.contains("cloudAuth") && section_enabled(&enabled, "cloudAuth") {
        let local_live = local_sections_input
            .get("cloudAuth")
            .map(|value| live_cloud_auth_items(&Section::from_json(value)))
            .unwrap_or(0);
        let remote_live = remote_sections_all
            .get("core")
            .and_then(|snapshot| snapshot.sections.get("cloudAuth"))
            .map(live_cloud_auth_items)
            .unwrap_or(0);
        if local_live == 0 && remote_live == 0 {
            if let Some((manifest, _, _)) = &remote_manifest {
                if let Ok(mut recovery_client) = v2_client_budget(
                    &remote,
                    &request.remote.password,
                    &engine.state.etag_mode,
                    allow_http,
                    allow_self,
                    1,
                    V2_RECOVERY_REQUEST_BUDGET,
                ) {
                    if let Some(section) =
                        recover_cloud_auth_from_old_blobs(&mut recovery_client, &namespace, manifest)
                    {
                        local_sections_input.insert("cloudAuth".to_owned(), section.to_json());
                    }
                }
            }
        }
    }

    let mut merged_all: BTreeMap<String, Section> = BTreeMap::new();
    let mut applied = Vec::new();
    let mut changed = Vec::new();
    let mut conflicts = Vec::new();
    let mut domain_merged: BTreeMap<String, BTreeMap<String, Section>> = BTreeMap::new();
    let mut write_domains = Vec::new();

    for domain in DOMAIN_NAMES {
        let local_raw: BTreeMap<String, Value> = local_sections_input.iter()
            .filter(|(name, _)| domain_of(name) == domain && section_enabled(&enabled, name))
            .map(|(name, value)| (name.clone(), value.clone()))
            .collect();
        let local_state = {
            let mut state = SyncState::default();
            state.sections = engine.state.sections.iter()
                .filter(|(name, _)| {
                    domain_of(name) == domain
                        && section_enabled(&enabled, name)
                        && !is_reset(name)
                })
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect();
            state
        };
        let (mut local_sections, _local_changed) = prepare_local(&local_raw, &request.clocks, &local_state, &engine.state.device_id, now);
        let remote_snapshot = remote_sections_all.get(domain);
        let remote_sections = remote_snapshot.map(|snap| snap.sections.clone()).unwrap_or_default();
        let remote_enabled: BTreeMap<String, Section> = remote_sections.iter()
            .filter(|(name, _)| section_enabled(&enabled, name))
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        let remote_disabled: BTreeMap<String, Section> = remote_sections.iter()
            .filter(|(name, _)| !section_enabled(&enabled, name))
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        let last_sections: BTreeMap<String, Section> = baseline_sections.iter()
            .filter(|(name, _)| {
                domain_of(name) == domain
                    && section_enabled(&enabled, name)
                    && !is_reset(name)
            })
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        for section_name in &reset_sections {
            if domain_of(section_name) != domain {
                continue;
            }
            // 老版本曾在未应用远端账号时把基线推进到空/远端状态；这次升级的
            // 首次同步忽略旧本地基线，并用高于远端墓碑的新 HLC 把本机仍存在的
            // 登录态重新发布，恢复被误删的网盘账号。
            let remote_max = remote_enabled.get(section_name).map(section_max_rev).unwrap_or_default();
            let local_max = local_sections.get(section_name).map(section_max_rev).unwrap_or_default();
            let rev = merge::next_rev(&local_max.max(remote_max), now, &engine.state.device_id);
            if let Some(section) = local_sections.get_mut(section_name) {
                section.rev = rev.clone();
                for item in section.items.values_mut() {
                    if !item.deleted {
                        item.rev = rev.clone();
                    }
                }
            }
        }
        let last_opt = if baseline.is_some() { Some(&last_sections) } else { None };
        let prefer_remote = local_state.sections.is_empty() && baseline.is_none() && request.first_sync != "local";
        let mode = request.mode.as_str();
        let output = match mode {
            "pull" => (remote_enabled.clone(), Vec::new(), Vec::new()),
            "push" => (push_merge(&local_sections, &remote_enabled, last_opt, &request.supported_keys, &engine.state.device_id, now), Vec::new(), Vec::new()),
            "init" => (local_sections.clone(), Vec::new(), Vec::new()),
            _ => {
                let out = merge::merge(merge::MergeInput {
                    local: &local_sections,
                    remote: &remote_enabled,
                    last: last_opt,
                    supported_keys: &request.supported_keys,
                    prefer_remote_values: prefer_remote,
                    now_ms: now,
                });
                (out.sections, out.conflicts, out.warnings)
            }
        };
        let (mut merged, conflicts_domain, warnings_domain) = output;
        for (name, section) in remote_disabled {
            merged.entry(name).or_insert(section);
        }
        warnings.extend(warnings_domain);
        conflicts.extend(conflicts_domain);
        for (name, section) in &merged {
            if domain_of(name) != domain || !section_enabled(&enabled, name) {
                continue;
            }
            if local_sections.get(name).is_none_or(|local| local.payload_view() != section.payload_view()) {
                applied.push(name.clone());
            }
            if remote_sections.get(name).is_none_or(|remote| remote.payload_view() != section.payload_view()) {
                changed.push(name.clone());
            }
        }
        let enabled_changes = remote_sections.iter().any(|(name, _)| section_enabled(&enabled, name))
            || merged.iter().any(|(name, _)| section_enabled(&enabled, name));
        let domain_changed = mode == "push"
            || mode == "init"
            || (remote_manifest.is_none() && (remote_snapshot.is_some() || enabled_changes))
            || sections_payload(&remote_sections) != sections_payload(&merged);
        if domain_changed && (merged.values().any(|section| !section.payload_view().is_null()) || remote_snapshot.is_some()) {
            write_domains.push(domain.to_string());
        }
        for (name, section) in &merged {
            merged_all.insert(name.clone(), section.clone());
        }
        domain_merged.insert(domain.to_string(), merged);
    }

    let remote_same = remote_manifest.is_some()
        && DOMAIN_NAMES.iter().all(|domain| {
            let remote = remote_sections_all
                .get(*domain)
                .map(|snap| sections_payload(&snap.sections))
                .unwrap_or_default();
            let merged = domain_merged
                .get(*domain)
                .map(sections_payload)
                .unwrap_or_default();
            remote == merged
        });

    let mut catalog_changed = false;
    if catalog_selected && section_enabled(&enabled, "cloudAuth") {
        if let Some(cloud_auth) = merged_all.get("cloudAuth") {
            let merged_cloud_auth = cloud_auth.to_json();
            catalog_changed =
                catalog_sync::bind_accounts_from_cloud_auth(&engine.data_dir, &merged_cloud_auth)? > 0;
        }
    }
    let writer = Writer {
        id: engine.state.device_id.clone(),
        name: if request.device.name.is_empty() { "DVPlayer".to_owned() } else { request.device.name.clone() },
        platform: request.device.platform.clone(),
        app_version: request.device.app_version.clone(),
    };
    let no_changes = remote_manifest.is_some()
        && remote_same
        && applied.is_empty()
        && changed.is_empty()
        && engine.state.pending.is_none();

    if no_changes {
        engine.state.sections = section_states(&merged_all);
        if let Some((manifest, _, sha)) = &remote_manifest {
            engine.state.domains = manifest
                .domains
                .iter()
                .map(|(name, entry)| (name.clone(), V2DomainState { generation: entry.generation, blob: entry.sha256.clone() }))
                .collect();
            engine.state.last_manifest_sha256 = sha.clone();
            engine.state.last_epoch = engine.state.last_epoch.max(
                manifest.domains.values().map(|entry| entry.generation).max().unwrap_or(0),
            );
        }
        engine.state.last_sync_at_ms = now;
        engine.state.last_result = "noChanges".to_owned();
        engine.clear_backoff();
        engine.persist()?;
        if catalog_selected {
            let _ = catalog_sync::take_dirty_if_same(
                &engine.data_dir,
                catalog_dirty_at_start.as_deref(),
            );
        }
        return Ok(SyncOutcome {
            status: "noChanges".to_owned(),
            package: None,
            applied,
            changed,
            conflicts,
            warnings,
            backup: None,
            package_id: String::new(),
            pending: false,
            catalog_changed,
            remote: RemoteState {
                epoch: remote_manifest.as_ref().map(|(m, _, _)| m.domains.values().map(|e| e.generation).max().unwrap_or(0)).unwrap_or(0),
                etag: remote_manifest.as_ref().map(|(_, etag, _)| etag.clone()).unwrap_or_default(),
                etag_mode: client.etag_mode.as_str().to_owned(),
            },
        });
    }

    let previous_manifest = remote_manifest.as_ref().map(|(m, _, _)| m.clone());
    let previous_etag = remote_manifest.as_ref().map(|(_, etag, _)| etag.clone());
    let previous_sha = remote_manifest.as_ref().map(|(_, _, sha)| sha.clone());
    let mut manifest = previous_manifest.clone().unwrap_or_else(|| V2Manifest {
        format: V2_FORMAT.to_owned(),
        version: V2_VERSION,
        kdf: keys.kdf.clone(),
        check: b64(keys.check_bytes()),
        wrapped_key: String::new(),
        domains: BTreeMap::new(),
    });
    if manifest.wrapped_key.is_empty() {
        manifest.wrapped_key = wrap_key(&keys, &namespace)?;
    }
    let mut new_domain_states = engine.state.domains.clone();
    for domain in &write_domains {
        let merged_domain = &domain_merged[domain];
        let previous_generation = manifest.domains.get(domain).map(|e| e.generation).unwrap_or(0)
            .max(engine.state.domains.get(domain).map(|d| d.generation).unwrap_or(0));
        let generation = previous_generation.saturating_add(1);
        let payload = json!({
            "format": V2_FORMAT,
            "version": V2_VERSION,
            "domain": domain,
            "generation": generation,
            "sections": sections_to_payload(merged_domain),
        });
        let plain = serde_json::to_vec(&payload).map_err(|_| SyncError::internal("域序列化失败"))?;
        let envelope = seal_domain(&namespace, domain, generation, &plain)?;
        let hash = sha256_hex(&envelope);
        let previous_entry = manifest.domains.get(domain).cloned();
        let put_domain_blob = |client: &mut WebDavClient, rel: &str, body: &[u8]| -> Result<(), SyncError> {
            let put = client.put_with_dirs(rel, body, PutCondition::None, true)?;
            match put.status {
                200 | 201 | 204 => Ok(()),
                401 | 403 => Err(SyncError::new(ErrorCode::AuthFailed, "没有写入权限")),
                507 => Err(SyncError::new(ErrorCode::NoSpace, "远端空间不足")),
                status => Err(SyncError::new(ErrorCode::Unreachable, format!("写入同步域失败（HTTP {status}）"))),
            }
        };
        let entry = if envelope.len() > V2_CHUNK_TARGET {
            let mut chunks = Vec::new();
            for part in envelope.chunks(V2_CHUNK_TARGET) {
                let chunk_hash = sha256_hex(part);
                let reuse = previous_entry.as_ref().is_some_and(|entry| {
                    entry.chunks.iter().any(|chunk| chunk.sha256 == chunk_hash)
                });
                if !reuse {
                    put_domain_blob(&mut client, &chunk_rel(&chunk_hash), part)?;
                }
                chunks.push(V2DomainChunk { sha256: chunk_hash, size: part.len() as u64 });
            }
            V2DomainEntry {
                generation,
                blob: String::new(),
                sha256: hash.clone(),
                size: envelope.len() as u64,
                chunks,
            }
        } else {
            let rel = domain_blob_rel(&hash);
            let reuse = previous_entry
                .as_ref()
                .is_some_and(|entry| entry.chunks.is_empty() && entry.sha256 == hash);
            if !reuse {
                put_domain_blob(&mut client, &rel, &envelope)?;
            }
            V2DomainEntry {
                generation,
                blob: rel,
                sha256: hash.clone(),
                size: envelope.len() as u64,
                chunks: Vec::new(),
            }
        };
        manifest.domains.insert(domain.clone(), entry);
        new_domain_states.insert(domain.clone(), V2DomainState { generation, blob: hash });
    }
    // 先构造并校验加密包，再写远端 manifest；避免 manifest 已推进后因包过大
    // 等本地错误导致下一次同步永久卡死。
    let new_epoch = engine.state.last_epoch.max(previous_manifest.as_ref().map(|m| m.domains.values().map(|d| d.generation).max().unwrap_or(0)).unwrap_or(0)).saturating_add(1).max(1);
    let mut package = PlainPackage::new(new_epoch, writer, now, sections_to_payload(&merged_all));
    package.seal_with_limit(V2_PACKAGE_MAX)?;
    let plain_package = package.to_json_with_limit(V2_PACKAGE_MAX)?;
    let (nonce, cipher) = crypto::encrypt(&keys, &header_aad(package.epoch), &plain_package)?;
    let package_envelope = encode_envelope(package.epoch, &nonce, &cipher);

    let manifest_bytes = serde_json::to_vec(&manifest).map_err(|_| SyncError::internal("manifest 序列化失败"))?;
    if previous_manifest.is_some() {
        let condition = manifest_condition(&client, previous_etag.as_deref());
        let mut put = client.put_with_dirs(V2_MANIFEST_REL, &manifest_bytes, condition.clone(), false)?;
        if matches!(put.status, 400 | 405 | 428 | 501) && matches!(condition, PutCondition::IfMatch(_) | PutCondition::IfNoneMatchStar) {
            client.etag_mode = EtagMode::Verify;
            put = client.put_with_dirs(V2_MANIFEST_REL, &manifest_bytes, PutCondition::None, false)?;
        }
        if put.status == 412 {
            return Err(SyncError::new(ErrorCode::Conflict, "远端已被其他设备更新"));
        }
        if !matches!(put.status, 200 | 201 | 204) {
            return Err(SyncError::new(ErrorCode::Unreachable, format!("写入 manifest 失败（HTTP {}）", put.status)));
        }
    } else {
        let condition = PutCondition::IfNoneMatchStar;
        let mut put = client.put_with_dirs(V2_MANIFEST_REL, &manifest_bytes, condition, false)?;
        if matches!(put.status, 400 | 405 | 428 | 501) {
            client.etag_mode = EtagMode::Verify;
            put = client.put_with_dirs(V2_MANIFEST_REL, &manifest_bytes, PutCondition::None, false)?;
        }
        if put.status == 412 {
            return Err(SyncError::new(ErrorCode::Conflict, "远端已被其他设备更新"));
        }
        if !matches!(put.status, 200 | 201 | 204) {
            return Err(SyncError::new(ErrorCode::Unreachable, format!("写入 manifest 失败（HTTP {}）", put.status)));
        }
    }
    let readback = client.get(V2_MANIFEST_REL, MAX_MANIFEST_BYTES)?;
    let manifest_sha = sha256_hex(&manifest_bytes);
    if sha256_hex(&readback.body) != manifest_sha {
        return Err(SyncError::new(ErrorCode::Conflict, "manifest 写后校验不一致"));
    }

    let new_domain_states: BTreeMap<String, V2DomainState> = manifest.domains.iter()
        .map(|(name, entry)| (name.clone(), V2DomainState { generation: entry.generation, blob: entry.sha256.clone() }))
        .collect();

    let pending = V2Pending {
        package_id: package.package_id.clone(),
        sections: section_states(&merged_all),
        domains: new_domain_states,
        manifest_sha256: manifest_sha.clone(),
        etag: readback.etag.clone(),
    };
    state::write_atomic(&engine.pending_path(), &package_envelope)?;
    engine.state.remote = resolve_v2_remote(engine, &request.remote);
    engine.state.remote.allow_http = remote.allow_http;
    engine.state.remote.allow_self_signed = remote.allow_self_signed;
    engine.state.etag_mode = client.etag_mode.as_str().to_owned();
    engine.state.last_epoch = new_epoch;
    engine.state.last_sync_at_ms = now;
    engine.state.last_manifest_sha256 = manifest_sha;
    engine.state.last_result = if previous_manifest.is_none() { "initialized" } else { "merged" }.to_owned();
    engine.state.pending = Some(pending);
    engine.clear_backoff();
    engine.persist()?;

    if catalog_selected {
        if let Some(section) = merged_all.get("cloudCatalog") {
            if section.kind == "map"
                && catalog_sync::apply_section_for_device(
                    &engine.data_dir, section, &engine.state.device_id)? > 0
            {
                catalog_changed = true;
            }
        }
        let _ = catalog_sync::take_dirty_if_same(
            &engine.data_dir,
            catalog_dirty_at_start.as_deref(),
        );
    }
    if watch_selected {
        if let Some(section) = merged_all.get("watch") {
            watch::merge_section(&engine.data_dir, &section.to_json())?;
        }
    }

    let mut response_package = package.clone();
    response_package.sections.retain(|name, _| section_enabled(&enabled, name));
    response_package.sections.remove("cloudCatalog");
    response_package.sections.remove("watch");
    Ok(SyncOutcome {
        status: if previous_manifest.is_none() { "initialized" } else { "merged" }.to_owned(),
        package: Some(serde_json::to_value(&response_package).map_err(|_| SyncError::internal("package json"))?),
        applied,
        changed,
        conflicts,
        warnings,
        backup: previous_sha,
        package_id: package.package_id.clone(),
        pending: true,
        catalog_changed,
        remote: RemoteState {
            epoch: new_epoch,
            etag: readback.etag,
            etag_mode: client.etag_mode.as_str().to_owned(),
        },
    })
}

fn section_name_for_value<'a>(sections: &'a BTreeMap<String, Section>, section: &Section) -> &'a str {
    sections.iter().find(|(_, value)| *value == section).map(|(name, _)| name.as_str()).unwrap_or("")
}

impl V2Engine {
    fn sync(&mut self, request: &V2SyncRequest, now: i64) -> Result<SyncOutcome, SyncError> {
        if !request.degraded.is_empty() {
            return Err(SyncError::new(ErrorCode::LocalDegraded, "部分本机配置读取失败，拒绝同步"));
        }
        let mode = if !request.mode.trim().is_empty() {
            request.mode.trim().to_owned()
        } else if request.manual {
            "manual".to_owned()
        } else {
            "auto".to_owned()
        };
        let mut adjusted = V2SyncRequest {
            remote: request.remote.clone(),
            passphrase: request.passphrase.clone(),
            device: request.device.clone(),
            mode: mode.clone(),
            first_sync: request.first_sync.clone(),
            sections: request.sections.clone(),
            supported_keys: request.supported_keys.clone(),
            clocks: request.clocks.clone(),
            degraded: request.degraded.clone(),
            enabled_sections: request.enabled_sections.clone(),
            reset_sections: request.reset_sections.clone(),
            manual: request.manual,
        };
        let _ = &mut adjusted;
        let mut last_error = None;
        for _ in 0..3 {
            match sync_once(self, &adjusted, now) {
                Ok(outcome) => return Ok(outcome),
                Err(error) if error.code == ErrorCode::Conflict => {
                    last_error = Some(error);
                    continue;
                }
                Err(error) => {
                    self.record_failure(&error, now);
                    self.state.last_result = error.code.as_str().to_owned();
                    let _ = self.persist();
                    return Err(error);
                }
            }
        }
        let error = last_error.unwrap_or_else(|| SyncError::internal("同步重试耗尽"));
        self.record_failure(&error, now);
        Err(error)
    }

    fn commit(&mut self, package_id: &str) -> Result<Value, SyncError> {
        let Some(pending) = self.state.pending.clone() else {
            return Err(SyncError::invalid_argument("没有待提交的同步结果"));
        };
        if package_id.is_empty() || pending.package_id != package_id {
            return Err(SyncError::invalid_argument("packageId 与待提交结果不一致"));
        }
        let from = self.pending_path();
        let to = self.last_path();
        let bytes = fs::read(&from).map_err(|_| SyncError::internal("无法读取同步基线"))?;
        state::write_atomic(&to, &bytes)?;
        let previous_state = self.state.clone();
        self.state.sections = pending.sections;
        self.state.domains = pending.domains;
        self.state.last_manifest_sha256 = pending.manifest_sha256;
        self.state.etag_mode = if self.state.etag_mode.is_empty() { "strong".to_owned() } else { self.state.etag_mode.clone() };
        self.state.pending = None;
        if let Err(error) = self.persist() {
            self.state = previous_state;
            return Err(error);
        }
        let _ = fs::remove_file(&from);
        Ok(json!({"ok": true}))
    }

    fn put_objects(&mut self, payload: &V2ObjectPutPayload) -> Result<Value, SyncError> {
        if payload.items.is_empty() {
            return Ok(json!({"objects": []}));
        }
        let remote = resolve_v2_remote(self, &payload.remote);
        let mut client = v2_client(&remote, &payload.remote.password, &self.state.etag_mode, remote.allow_http, remote.allow_self_signed, 1)?;
        let manifest_file = client.get_optional(V2_MANIFEST_REL, MAX_MANIFEST_BYTES)?
            .ok_or_else(|| SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"))?;
        let manifest: V2Manifest = serde_json::from_slice(&manifest_file.body).map_err(|_| SyncError::remote_corrupt("v2 manifest 无效"))?;
        manifest.validate()?;
        let keys = crypto::derive_keys(&manifest.kdf, &payload.passphrase)?;
        if !keys.check_matches(&decode_b64(&manifest.check, "check")?) {
            return Err(SyncError::new(ErrorCode::WrongPassphrase, "同步口令不正确"));
        }
        let namespace = unwrap_key(&keys, &manifest.wrapped_key)?;
        let mut out = Vec::new();
        for item in &payload.items {
            let plain = decode_b64(item, "object")?;
            let id = object_id(&namespace, &plain);
            let rel = format!("{V2_OBJECTS_DIR}/{id}");
            let body = seal_object(&namespace, &id, &plain)?;
            let mut put = client.put_with_dirs(&rel, &body, PutCondition::IfNoneMatchStar, true)?;
            if matches!(put.status, 400 | 405 | 428 | 501) {
                put = client.put_with_dirs(&rel, &body, PutCondition::None, true)?;
            }
            if put.status == 412 {
                // 某些网盘的 WebDAV 把不支持的条件头也回成 412；读回确认对象确实存在才能复用。
                if client.get_optional(&rel, V2_OBJECT_MAX + 4096).ok().flatten().is_none() {
                    put = client.put_with_dirs(&rel, &body, PutCondition::None, true)?;
                }
            }
            if !matches!(put.status, 200 | 201 | 204 | 412) {
                return Err(SyncError::new(ErrorCode::Unreachable, format!("写入对象失败（HTTP {}）", put.status)));
            }
            out.push(json!({"objectId": id, "size": plain.len()}));
        }
        Ok(json!({"objects": out}))
    }

    fn get_objects(&self, payload: &V2ObjectGetPayload) -> Result<Value, SyncError> {
        let remote = resolve_v2_remote(self, &payload.remote);
        let mut client = v2_client(&remote, &payload.remote.password, &self.state.etag_mode, remote.allow_http, remote.allow_self_signed, 1)?;
        let (_, namespace, _, _) = open_remote_keys(&mut client, &payload.passphrase)?;
        let mut out = Vec::new();
        for id in &payload.ids {
            if id.len() != 64 || !is_sha256_hex(id) {
                return Err(SyncError::invalid_argument("objectId 无效"));
            }
            let file = client.get(&format!("{V2_OBJECTS_DIR}/{id}"), V2_OBJECT_MAX + 4096)?;
            let plain = open_object(&namespace, id, &file.body)?;
            if object_id(&namespace, &plain) != *id {
                return Err(SyncError::remote_corrupt("对象哈希不一致"));
            }
            out.push(json!({"objectId": id, "dataBase64": b64(&plain)}));
        }
        Ok(json!({"objects": out}))
    }

    fn flush_objects(&mut self, payload: &V2ObjectFlushPayload) -> Result<Value, SyncError> {
        let items = object_store::queue_items(&self.data_dir);
        if items.is_empty() {
            return Ok(json!({"uploaded": 0, "remaining": 0, "objects": []}));
        }
        let remote = resolve_v2_remote(self, &payload.remote);
        let mut client = v2_client(
            &remote,
            &payload.remote.password,
            &self.state.etag_mode,
            remote.allow_http,
            remote.allow_self_signed,
            1,
        )?;
        let (_, namespace, _, _) = open_remote_keys(&mut client, &payload.passphrase)?;
        let limit = payload.max_items.unwrap_or(16).clamp(1, 64);
        let mut uploaded = Vec::new();
        let mut dropped = 0usize;
        for item in items.into_iter().take(limit) {
            let Some(path) = object_store::queue_local_file(&self.data_dir, &item.path) else {
                object_store::remove_from_queue(&self.data_dir, &item.sha256);
                dropped += 1;
                continue;
            };
            let bytes = match fs::read(&path) {
                Ok(bytes) => bytes,
                Err(_) => {
                    object_store::remove_from_queue(&self.data_dir, &item.sha256);
                    dropped += 1;
                    continue;
                }
            };
            if bytes.len() != item.size as usize || sha256_hex(&bytes) != item.sha256 {
                object_store::remove_from_queue(&self.data_dir, &item.sha256);
                dropped += 1;
                continue;
            }
            if bytes.len() > V2_OBJECT_MAX || bytes.is_empty() {
                object_store::remove_from_queue(&self.data_dir, &item.sha256);
                dropped += 1;
                continue;
            }
            let id = object_id(&namespace, &bytes);
            let rel = format!("{V2_OBJECTS_DIR}/{id}");
            let body = seal_object(&namespace, &id, &bytes)?;
            let mut put = client.put_with_dirs(&rel, &body, PutCondition::IfNoneMatchStar, true)?;
            if matches!(put.status, 400 | 405 | 428 | 501) {
                put = client.put_with_dirs(&rel, &body, PutCondition::None, true)?;
            }
            if put.status == 412 {
                match client.get_optional(&rel, V2_OBJECT_MAX + 4096)? {
                    Some(existing) => {
                        let existing_plain = open_object(&namespace, &id, &existing.body)?;
                        if object_id(&namespace, &existing_plain) != id {
                            return Err(SyncError::remote_corrupt("对象内容与哈希不一致"));
                        }
                    }
                    None => {
                        put = client.put_with_dirs(&rel, &body, PutCondition::None, true)?;
                    }
                }
            }
            if !matches!(put.status, 200 | 201 | 204 | 412) {
                return Err(SyncError::new(
                    ErrorCode::Unreachable,
                    format!("写入对象失败（HTTP {}）", put.status),
                ));
            }
            let info = object_store::ObjectInfo {
                object_id: id.clone(),
                mime: item.mime.clone(),
                size: item.size,
                width: item.width,
                height: item.height,
            };
            object_store::mark_uploaded(&self.data_dir, &item, &info)?;
            uploaded.push(json!({"objectId": id, "sha256": item.sha256, "size": item.size}));
        }
        if dropped > 0 {
            // 被丢弃的对象引用已经写进远端 catalog;标脏让下一次同步去掉悬空引用。
            catalog_sync::mark_dirty(&self.data_dir, "object-flush-dropped");
        }
        Ok(json!({
            "uploaded": uploaded.len(),
            "dropped": dropped,
            "remaining": object_store::queue_len(&self.data_dir),
            "objects": uploaded,
        }))
    }

    fn cache_object(&self, payload: &V2ObjectCachePayload) -> Result<Value, SyncError> {
        let id = payload.object_id.as_str();
        if id.len() != 64 || !is_sha256_hex(id) {
            return Err(SyncError::invalid_argument("objectId 无效"));
        }
        if !payload.refresh {
            if let Ok(Some(path)) = object_store::cache_touch(&self.data_dir, id) {
                let size = fs::metadata(&path).map(|meta| meta.len()).unwrap_or(0);
                return Ok(json!({
                    "objectId": id,
                    "path": path.to_string_lossy(),
                    "size": size,
                    "cached": true,
                }));
            }
        }
        let remote = resolve_v2_remote(self, &payload.remote);
        let mut client = v2_client(
            &remote,
            &payload.remote.password,
            &self.state.etag_mode,
            remote.allow_http,
            remote.allow_self_signed,
            1,
        )?;
        let (_, namespace, _, _) = open_remote_keys(&mut client, &payload.passphrase)?;
        let file = client.get(&format!("{V2_OBJECTS_DIR}/{id}"), V2_OBJECT_MAX + 4096)?;
        let plain = open_object(&namespace, id, &file.body)?;
        if object_id(&namespace, &plain) != id {
            return Err(SyncError::remote_corrupt("对象哈希不一致"));
        }
        let path = object_store::cache_put(
            &self.data_dir,
            id,
            &plain,
            "",
            payload.max_bytes,
        )?;
        Ok(json!({
            "objectId": id,
            "path": path.to_string_lossy(),
            "size": plain.len(),
            "cached": true,
        }))
    }

    fn change_passphrase(&mut self, payload: &V2PassphraseChangePayload) -> Result<Value, SyncError> {
        if self.state.pending.is_some() {
            return Err(SyncError::invalid_argument("有未完成的同步结果，请先完成同步再更新口令"));
        }
        let remote = resolve_v2_remote(self, &payload.remote);
        let mut client = v2_client_budget(
            &remote,
            &payload.remote.password,
            &self.state.etag_mode,
            remote.allow_http,
            remote.allow_self_signed,
            1,
            V2_PASSPHRASE_REQUEST_BUDGET,
        )?;
        let (old_keys, old_ns, manifest, file) =
            open_remote_keys(&mut client, &payload.passphrase)?;
        let new_kdf = KdfParams::new(crypto::random_salt()?);
        let new_keys = crypto::derive_keys(&new_kdf, &payload.new_passphrase)?;
        let new_ns = crypto::random_bytes::<32>()?;

        // 先读取并重加密本机基线，避免远端已换口令后本地旧密钥包不可读。
        let local_baseline = if let Ok(last_bytes) = fs::read(self.last_path()) {
            let envelope = decode_envelope(&last_bytes)
                .map_err(|_| SyncError::internal("本机同步基线损坏，未更新口令"))?;
            let plain = crypto::decrypt(
                &old_keys,
                &header_aad(envelope.epoch),
                &envelope.nonce,
                &envelope.ciphertext,
            )
            .map_err(|_| SyncError::internal("本机同步基线无法解密，未更新口令"))?;
            let package = PlainPackage::from_json(&plain)
                .map_err(|_| SyncError::internal("本机同步基线损坏，未更新口令"))?;
            Some(package)
        } else {
            None
        };

        let mut mapping = BTreeMap::new();
        let mut old_objects = Vec::new();
        let mut new_objects = std::collections::BTreeSet::new();
        let mut object_entries = Vec::new();
        match client.propfind(V2_OBJECTS_DIR, 1) {
            Ok(listing) => {
                for entry in listing.entries {
                    let path = entry.href.split('?').next().unwrap_or("");
                    let name = path.rsplit('/').next().unwrap_or("");
                    if name.len() == 64 && is_sha256_hex(name) {
                        object_entries.push((name.to_owned(), format!("{V2_OBJECTS_DIR}/{name}")));
                    }
                }
            }
            Err(error) if error.code == ErrorCode::RemoteMissing => {}
            Err(error) => return Err(error),
        }
        if object_entries.len() > V2_PASSPHRASE_MAX_OBJECTS {
            return Err(SyncError::too_large("同步对象数量超过口令轮换上限，远端未修改"));
        }
        for (name, rel) in object_entries {
            let held = client.get(&rel, V2_OBJECT_MAX + 4096)?;
            let plain = open_object(&old_ns, &name, &held.body)?;
            if object_id(&old_ns, &plain) != name {
                return Err(SyncError::remote_corrupt("对象哈希不一致"));
            }
            let new_id = object_id(&new_ns, &plain);
            let body = seal_object(&new_ns, &new_id, &plain)?;
            let new_rel = format!("{V2_OBJECTS_DIR}/{new_id}");
            let mut put = client.put_with_dirs(&new_rel, &body, PutCondition::IfNoneMatchStar, true)?;
            if matches!(put.status, 400 | 405 | 428 | 501) {
                put = client.put_with_dirs(&new_rel, &body, PutCondition::None, true)?;
            }
            if put.status == 412 {
                match client.get_optional(&new_rel, V2_OBJECT_MAX + 4096)? {
                    Some(existing) => {
                        let existing_plain = open_object(&new_ns, &new_id, &existing.body)?;
                        if object_id(&new_ns, &existing_plain) != new_id {
                            return Err(SyncError::remote_corrupt("重新加密对象内容不一致"));
                        }
                    }
                    None => {
                        put = client.put_with_dirs(&new_rel, &body, PutCondition::None, true)?;
                    }
                }
            }
            if !matches!(put.status, 200 | 201 | 204 | 412) {
                return Err(SyncError::new(ErrorCode::Unreachable, "重新加密对象失败"));
            }
            mapping.insert(name, new_id.clone());
            old_objects.push(rel);
            new_objects.insert(new_id);
        }
        // 在切换远端 manifest 前先构造并校验用新钥匙加密的本地基线，避免
        // 大基线超过包上限时远端已换钥匙而本地 last.dvpkg 仍无法更新。
        let rotated_last = if let Some(mut package) = local_baseline {
            for value in package.sections.values_mut() {
                object_store::replace_object_ids_value(value, &mapping);
            }
            package.seal_with_limit(V2_PACKAGE_MAX)?;
            let plain = package.to_json_with_limit(V2_PACKAGE_MAX)?;
            let (nonce, cipher) = crypto::encrypt(&new_keys, &header_aad(package.epoch), &plain)?;
            Some((encode_envelope(package.epoch, &nonce, &cipher),
                  section_states(&sections_from_package(&package))))
        } else {
            None
        };

        let mut old_domain_paths = std::collections::BTreeSet::new();
        let mut new_domain_paths = std::collections::BTreeSet::new();
        let mut new_entries = BTreeMap::new();
        let put_blob = |client: &mut WebDavClient, rel: &str, body: &[u8]| -> Result<(), SyncError> {
            let put = client.put_with_dirs(rel, body, PutCondition::None, true)?;
            match put.status {
                200 | 201 | 204 => Ok(()),
                401 | 403 => Err(SyncError::new(ErrorCode::AuthFailed, "没有写入权限")),
                507 => Err(SyncError::new(ErrorCode::NoSpace, "远端空间不足")),
                status => Err(SyncError::new(ErrorCode::Unreachable, format!("写入同步域失败（HTTP {status}）"))),
            }
        };
        for (name, entry) in &manifest.domains {
            if entry.chunks.is_empty() {
                old_domain_paths.insert(domain_blob_rel(&entry.sha256));
            } else {
                for chunk in &entry.chunks {
                    old_domain_paths.insert(chunk_rel(&chunk.sha256));
                }
            }
            let snapshot = read_domain(&mut client, &old_ns, name, entry)?;
            let mut sections_value = serde_json::to_value(sections_to_payload(&snapshot.sections))
                .map_err(|_| SyncError::internal("域序列化失败"))?;
            object_store::replace_object_ids_value(&mut sections_value, &mapping);
            let payload = json!({
                "format": V2_FORMAT,
                "version": V2_VERSION,
                "domain": name,
                "generation": entry.generation,
                "sections": sections_value,
            });
            let plain = serde_json::to_vec(&payload).map_err(|_| SyncError::internal("域序列化失败"))?;
            let envelope = seal_domain(&new_ns, name, entry.generation, &plain)?;
            let hash = sha256_hex(&envelope);
            let new_entry = if envelope.len() > V2_CHUNK_TARGET {
                let mut chunks = Vec::new();
                for part in envelope.chunks(V2_CHUNK_TARGET) {
                    let chunk_hash = sha256_hex(part);
                    let rel = chunk_rel(&chunk_hash);
                    put_blob(&mut client, &rel, part)?;
                    new_domain_paths.insert(rel);
                    chunks.push(V2DomainChunk { sha256: chunk_hash, size: part.len() as u64 });
                }
                V2DomainEntry {
                    generation: entry.generation,
                    blob: String::new(),
                    sha256: hash,
                    size: envelope.len() as u64,
                    chunks,
                }
            } else {
                let rel = domain_blob_rel(&hash);
                put_blob(&mut client, &rel, &envelope)?;
                new_domain_paths.insert(rel.clone());
                V2DomainEntry {
                    generation: entry.generation,
                    blob: rel,
                    sha256: hash,
                    size: envelope.len() as u64,
                    chunks: Vec::new(),
                }
            };
            new_entries.insert(name.clone(), new_entry);
        }

        let new_manifest = V2Manifest {
            format: V2_FORMAT.to_owned(),
            version: V2_VERSION,
            kdf: new_keys.kdf.clone(),
            check: b64(new_keys.check_bytes()),
            wrapped_key: wrap_key(&new_keys, &new_ns)?,
            domains: new_entries,
        };
        new_manifest.validate()?;
        let bytes = serde_json::to_vec(&new_manifest).map_err(|_| SyncError::internal("manifest 序列化失败"))?;
        let condition = manifest_condition(&client, (!file.etag.is_empty()).then_some(file.etag.as_str()));
        let mut put = client.put_with_dirs(V2_MANIFEST_REL, &bytes, condition.clone(), false)?;
        if matches!(put.status, 400 | 405 | 428 | 501)
            && matches!(condition, PutCondition::IfMatch(_) | PutCondition::IfNoneMatchStar)
        {
            client.etag_mode = EtagMode::Verify;
            put = client.put_with_dirs(V2_MANIFEST_REL, &bytes, PutCondition::None, false)?;
        }
        if put.status == 412 {
            return Err(SyncError::new(ErrorCode::Conflict, "远端已被其他设备更新"));
        }
        if !matches!(put.status, 200 | 201 | 204) {
            return Err(SyncError::new(
                ErrorCode::Unreachable,
                format!("写入 manifest 失败（HTTP {}）", put.status),
            ));
        }
        let readback = client.get(V2_MANIFEST_REL, MAX_MANIFEST_BYTES)?;
        if sha256_hex(&readback.body) != sha256_hex(&bytes) {
            return Err(SyncError::new(ErrorCode::Conflict, "manifest 写后校验不一致"));
        }

        catalog_sync::remap_object_refs(&self.data_dir, &mapping)?;
        object_store::apply_object_id_remap(&self.data_dir, &mapping)?;
        if let Some((envelope, sections)) = rotated_last {
            state::write_atomic(&self.last_path(), &envelope)?;
            self.state.sections = sections;
        } else {
            self.state.sections.clear();
        }

        self.state.domains = new_manifest
            .domains
            .iter()
            .map(|(name, entry)| (name.clone(), V2DomainState { generation: entry.generation, blob: entry.sha256.clone() }))
            .collect();
        self.state.etag_mode = client.etag_mode.as_str().to_owned();
        self.state.last_manifest_sha256 = sha256_hex(&bytes);
        self.persist()?;

        let mut stale_files = 0usize;
        for rel in old_domain_paths {
            if new_domain_paths.contains(&rel) {
                continue;
            }
            match client.delete(&rel) {
                Ok(200 | 204 | 404) => {}
                _ => stale_files += 1,
            }
        }
        for rel in old_objects {
            if let Some(name) = rel.rsplit('/').next() {
                if new_objects.contains(name) {
                    continue;
                }
            }
            match client.delete(&rel) {
                Ok(200 | 204 | 404) => {}
                _ => stale_files += 1,
            }
        }
        Ok(json!({
            "ok": true,
            "rotatedObjects": mapping.len(),
            "staleFiles": stale_files,
        }))
    }

    fn maintain(&mut self, payload: &V2MaintainPayload) -> Result<Value, SyncError> {
        let now = payload.now_ms.unwrap_or_else(state::now_ms);
        if payload.if_due
            && self.state.last_maintenance_at_ms > 0
            && now.saturating_sub(self.state.last_maintenance_at_ms) < 7 * 24 * 60 * 60 * 1000
        {
            return Ok(json!({
                "skipped": true,
                "deletedBlobs": 0,
                "deletedObjects": 0,
                "skippedEntries": 0,
            }));
        }
        let remote = resolve_v2_remote(self, &payload.remote);
        let mut client = v2_client_budget(
            &remote,
            &payload.remote.password,
            &self.state.etag_mode,
            remote.allow_http,
            remote.allow_self_signed,
            1,
            256,
        )?;
        let (_, namespace, manifest, _) = open_remote_keys(&mut client, &payload.passphrase)?;
        let mut referenced_blobs = std::collections::BTreeSet::new();
        for entry in manifest.domains.values() {
            if entry.chunks.is_empty() {
                referenced_blobs.insert(entry.sha256.clone());
            } else {
                for chunk in &entry.chunks {
                    referenced_blobs.insert(chunk.sha256.clone());
                }
            }
        }
        let mut deleted_blobs = 0usize;
        let mut deleted_objects = 0usize;
        let mut skipped = 0usize;
        match client.propfind(V2_BLOBS_DIR, 1) {
            Ok(listing) => {
                for entry in listing.entries {
                    let path = entry.href.split('?').next().unwrap_or("");
                    let name = path.rsplit('/').next().unwrap_or("");
                    let Some(hash) = name.strip_suffix(".dvpkg") else { continue };
                    if !is_sha256_hex(hash) || referenced_blobs.contains(hash) {
                        continue;
                    }
                    let age_ok = entry
                        .modified
                        .as_deref()
                        .and_then(parse_http_date_ms)
                        .is_some_and(|modified| now.saturating_sub(modified) > V2_MAINTENANCE_GRACE_MS);
                    if !age_ok {
                        continue;
                    }
                    let status = client.delete(&domain_blob_rel(hash))?;
                    match status {
                        200 | 204 | 404 => deleted_blobs += 1,
                        401 | 403 => return Err(SyncError::new(ErrorCode::AuthFailed, "没有删除权限")),
                        429 => return Err(SyncError::new(ErrorCode::RateLimited, "远端限流")),
                        _ => skipped += 1,
                    }
                }
            }
            Err(error) if error.code == ErrorCode::RemoteMissing => {}
            Err(error) => return Err(error),
        }
        if !payload.skip_objects && self.data_dir.join("cloud-library.sqlite3").is_file() {
            let mut referenced_objects: std::collections::BTreeSet<String> =
                catalog_sync::referenced_object_ids(&self.data_dir)?.into_iter().collect();
            referenced_objects.extend(
                object_store::object_map(&self.data_dir)
                    .into_values()
                    .map(|info| info.object_id),
            );
            // 本机数据库可能尚未包含其它设备刚上传的库条目；远端合并后的
            // catalog 仍引用这些对象时也必须保留，不能按本机视图删除。
            for (name, entry) in &manifest.domains {
                let snapshot = read_domain(&mut client, &namespace, name, entry)?;
                for section in snapshot.sections.values() {
                    collect_object_ids(&section.to_json(), &mut referenced_objects);
                }
            }
            match client.propfind(V2_OBJECTS_DIR, 1) {
                Ok(listing) => {
                    for entry in listing.entries {
                        let path = entry.href.split('?').next().unwrap_or("");
                        let name = path.rsplit('/').next().unwrap_or("");
                        if name.len() != 64 || !is_sha256_hex(name) || referenced_objects.contains(name) {
                            continue;
                        }
                        let age_ok = entry
                            .modified
                            .as_deref()
                            .and_then(parse_http_date_ms)
                            .is_some_and(|modified| now.saturating_sub(modified) > V2_OBJECT_GRACE_MS);
                        if !age_ok {
                            continue;
                        }
                        let status = client.delete(&format!("{V2_OBJECTS_DIR}/{name}"))?;
                        match status {
                            200 | 204 | 404 => deleted_objects += 1,
                            401 | 403 => return Err(SyncError::new(ErrorCode::AuthFailed, "没有删除权限")),
                            429 => return Err(SyncError::new(ErrorCode::RateLimited, "远端限流")),
                            _ => skipped += 1,
                        }
                    }
                }
                Err(error) if error.code == ErrorCode::RemoteMissing => {}
                Err(error) => return Err(error),
            }
        }
        self.state.last_maintenance_at_ms = now;
        let _ = self.persist();
        Ok(json!({
            "deletedBlobs": deleted_blobs,
            "deletedObjects": deleted_objects,
            "skipped": skipped,
            "skippedEntries": 0,
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn domain_and_object_roundtrip() {
        let kdf = KdfParams::new([3u8; 16]);
        let keys = crypto::derive_keys(&kdf, "test-passphrase").unwrap();
        let namespace = crypto::random_bytes::<32>().unwrap();
        let wrapped = wrap_key(&keys, &namespace).unwrap();
        assert_eq!(unwrap_key(&keys, &wrapped).unwrap(), namespace);
        let sealed = seal_domain(&namespace, "watch", 7, b"{\"sections\":{}}").unwrap();
        let (generation, plain) = open_domain(&namespace, "watch", &sealed).unwrap();
        assert_eq!(generation, 7);
        assert_eq!(plain, b"{\"sections\":{}}");
        assert!(open_domain(&namespace, "core", &sealed).is_err());
        let image = b"poster-bytes";
        let id = object_id(&namespace, image);
        let object = seal_object(&namespace, &id, image).unwrap();
        assert_eq!(open_object(&namespace, &id, &object).unwrap(), image);
    }

    #[test]
    fn backoff_records_retry_after_and_schedule_reopens() {
        let dir = tempfile::tempdir().unwrap();
        let mut engine = V2Engine::open(dir.path()).unwrap();
        let mut error = SyncError::new(ErrorCode::RateLimited, "限流");
        error.retry_after_ms = Some(120_000);
        engine.record_failure(&error, 1_000);
        assert_eq!(engine.state.backoff_until_ms, 121_000);
        assert_eq!(engine.schedule(61_000, 0)["allowed"], false);
        assert_eq!(engine.schedule(121_000, 0)["allowed"], true);
        engine.clear_backoff();
        assert_eq!(engine.state.backoff_until_ms, 0);
    }
}

pub(super) fn dispatch(op: &str, payload: &Value) -> Result<Value> {
    let dir = resolve_data_dir(payload)?;
    match op {
        "status" => {
            let _gate = SyncGate::acquire()?;
            let engine = V2Engine::open(&dir)?;
            Ok(json!({
                "schema": 2,
                "lastSyncAtMs": engine.state.last_sync_at_ms,
                "lastResult": engine.state.last_result,
                "retryAfterMs": (engine.state.backoff_until_ms - state::now_ms()).max(0),
                "pending": engine.state.pending.is_some(),
                "objectQueue": object_store::queue_len(&dir),
                "catalogDirty": dir.join("sync").join("catalog-dirty.json").is_file(),
                "domains": engine.state.domains,
            }))
        }
        "schedule" => {
            let _gate = SyncGate::acquire()?;
            let engine = V2Engine::open(&dir)?;
            let input: V2SchedulePayload = from_value(payload)?;
            let interval = input.min_interval_ms.unwrap_or(0);
            let interval = if interval > 0 { interval.max(30_000) } else { 0 };
            Ok(engine.schedule(input.now_ms.unwrap_or_else(state::now_ms), interval))
        }
        "sync" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = V2Engine::open(&dir)?;
            let input: V2SyncRequest = from_value(payload)?;
            let outcome = engine.sync(&input, state::now_ms())?;
            serde_json::to_value(outcome).map_err(|_| SyncError::internal("结果序列化失败"))
        }
        "commit" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = V2Engine::open(&dir)?;
            let input: V2CommitPayload = from_value(payload)?;
            engine.commit(&input.package_id)
        }
        "object.put" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = V2Engine::open(&dir)?;
            let input: V2ObjectPutPayload = from_value(payload)?;
            engine.put_objects(&input)
        }
        "object.get" => {
            let _gate = SyncGate::acquire()?;
            let engine = V2Engine::open(&dir)?;
            let input: V2ObjectGetPayload = from_value(payload)?;
            engine.get_objects(&input)
        }
        "object.flush" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = V2Engine::open(&dir)?;
            let input: V2ObjectFlushPayload = from_value(payload)?;
            engine.flush_objects(&input)
        }
        "object.cache" => {
            // 只读远端对象 + 本地缓存，不能占全局 SyncGate：自动同步进行中首页
            // 仍要能懒加载海报，否则一次 busy 就把卡片永久留在占位图。
            // 本地缓存索引的并发互斥在 object_store 内单独处理。
            let engine = V2Engine::open(&dir)?;
            let input: V2ObjectCachePayload = from_value(payload)?;
            engine.cache_object(&input)
        }
        "passphrase.change" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = V2Engine::open(&dir)?;
            let input: V2PassphraseChangePayload = from_value(payload)?;
            engine.change_passphrase(&input)
        }
        "maintain" => {
            let _gate = SyncGate::acquire()?;
            let mut engine = V2Engine::open(&dir)?;
            let input: V2MaintainPayload = from_value(payload)?;
            engine.maintain(&input)
        }
        _ => Err(SyncError::invalid_argument("不支持的 v2 同步操作")),
    }
}
