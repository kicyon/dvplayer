//! 自定义源的私有资产与实例状态存储。
//!
//! 目录布局（都在用户数据目录下，权限 0700/0600）：
//!
//! ```text
//! <data_dir>/custom-sources/
//!   assets/<asset_id>/manifest.json   非敏感元数据 / 权限 / 分类快照 / 订阅地址（私有）
//!   assets/<asset_id>/package.bin     原始导入字节（明文 JS/JSON 或 DVENC 密文）
//!   assets/<asset_id>/package.prev    上次成功版本（更新失败/回滚用）
//!   instances/<instance_id>/state.json 设置、站点选择、收藏、进度、记录、脚本 KV
//!   staging/<stage_id>/package.bin     预览暂存；确认前不生效
//!   staging/<stage_id>/meta.json
//! ```
//!
//! 普通 `SourceConfig` 只保存 `kind = "custom"` 与 `base = asset_id` 引用；
//! 私有资产与实例状态通过 WebDAV v2 的端到端加密 `customSources` 分区同步，
//! 不进入日志、明文备份或普通 `sources` 分区。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::error::{MediaError, Result};
use crate::models::{MediaKind, PlayRecord};

pub const STORE_SUBDIR: &str = "custom-sources";
pub const MAX_STORE_BYTES: usize = 5 * 1024 * 1024;
pub const STAGE_TTL_MS: u64 = 24 * 3600 * 1000;

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Permissions {
    pub domains: Vec<String>,
    /// 需要的宿主能力，例如 `html` / `browserSession` / `http` / `crypto` / `storage`。
    pub capabilities: Vec<String>,
    /// 宿主无法安全提供的声明能力及原因。
    pub unsupported: Vec<String>,
    /// 来源声明允许明文 HTTP（仍需用户逐来源确认）。
    pub http: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SettingsField {
    pub key: String,
    pub label: String,
    /// `url` / `text` / `number` / `select` / `bool`。
    #[serde(rename = "type")]
    pub kind: String,
    pub required: bool,
    pub default: Value,
    pub help: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub min: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub step: Option<f64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub options: Vec<FieldOption>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FieldOption {
    pub label: String,
    pub value: Value,
    #[serde(default)]
    pub home: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TvBoxSiteSummary {
    pub key: String,
    pub name: String,
    #[serde(rename = "type")]
    pub site_type: i64,
    pub api: String,
    #[serde(default)]
    pub ext_kind: String,
    /// `supported` / `unsupported`
    pub status: String,
    #[serde(default)]
    pub reason: String,
    pub searchable: bool,
    pub quick_search: bool,
    pub filterable: bool,
    #[serde(default)]
    pub http: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct TvBoxLiveSummary {
    pub name: String,
    #[serde(rename = "type")]
    pub live_type: i64,
    pub url: String,
    pub ua: String,
    pub referer: String,
    pub status: String,
    pub reason: String,
    pub http: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct TvBoxSummary {
    pub warehouses: Vec<Warehouse>,
    pub sites: Vec<TvBoxSiteSummary>,
    pub lives: Vec<TvBoxLiveSummary>,
    pub parse_count: usize,
    pub spider_present: bool,
    pub spider_declared_md5: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Warehouse {
    pub name: String,
    /// 原始地址只存私有 manifest / staging；预览接口只回 `host`。
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub host: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct PlaylistSummary {
    pub channel_count: usize,
    pub groups: Vec<String>,
    pub tvg_urls: Vec<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AssetManifest {
    pub asset_id: String,
    /// `dvplayer` / `tvbox` / `playlist`
    pub format: String,
    pub source_format_code: u8,
    pub display_name: String,
    pub version: String,
    pub author: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub definition_id: String,
    /// 协议版本；DVPlayer 为 `dvplayer`。
    pub api: String,
    pub requires: Vec<String>,
    pub allow_http_declared: bool,
    pub permissions: Permissions,
    /// 原始导入字节的 SHA-256（hex）。
    pub fingerprint: String,
    pub encrypted: bool,
    pub signature_present: bool,
    /// `unsigned` / `encrypted-local` / `signed-unverified`
    pub trust: String,
    pub settings_fields: Vec<SettingsField>,
    pub allowed_hosts: Vec<String>,
    /// 脚本声明的缓存 TTL（秒）。
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub cache_seconds: BTreeMap<String, u64>,
    /// 订阅原址（可能带令牌）：只在私有存储和端到端加密同步分区，不进入日志或普通配置。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub source_url: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub user_agent: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub etag: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_modified: Option<String>,
    pub fetched_at_ms: u64,
    /// 可选内嵌图标（加密包解出的 PNG 的 Base64，无前缀）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon_png: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tvbox: Option<TvBoxSummary>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub playlist: Option<PlaylistSummary>,
    /// 上次成功更新的指纹与权限摘要（用于显示变化）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub previous_fingerprint: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub live_source_urls: Vec<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StagingMeta {
    pub stage_id: String,
    pub manifest: AssetManifest,
    pub created_at_ms: u64,
    /// 输入来源：`file:<name>` 或 `url`（URL 只在私有暂存里）。
    #[serde(default)]
    pub input_name: String,
    #[serde(default)]
    pub needs_key: bool,
    /// 多仓配置的当前层级（递归已选路径）。
    #[serde(default)]
    pub warehouse_parent: Vec<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct ProgressEntry {
    pub position_seconds: u64,
    pub duration_seconds: u64,
    pub updated_at_ms: u64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ItemMeta {
    pub item_id: String,
    pub title: String,
    pub kind: MediaKind,
    pub poster_path: Option<String>,
    pub backdrop_path: Option<String>,
    pub parent_id: Option<String>,
    pub parent_title: Option<String>,
    pub series_id: Option<String>,
    pub series_title: Option<String>,
    pub season_number: Option<i32>,
    pub episode_number: Option<i32>,
    pub overview: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct InstanceState {
    pub settings: BTreeMap<String, Value>,
    pub allow_http_confirmed: bool,
    /// TVBox 已选站点 key（∅ 为脚本/list 源）。
    pub enabled_sites: Vec<String>,
    /// 直播条目下标（针对 manifest.lives）。
    pub enabled_lives: Vec<usize>,
    pub default_site: Option<String>,
    pub hidden_sites: Vec<String>,
    pub favorites: Vec<String>,
    pub watched: BTreeMap<String, bool>,
    pub progress: BTreeMap<String, ProgressEntry>,
    pub records: Vec<PlayRecord>,
    /// DVPlayer `store.get/set/remove` 的持久化（上限 5 MiB）。
    pub store: BTreeMap<String, String>,
    pub meta: BTreeMap<String, ItemMeta>,
    /// 仅在本次连接内限流。旧版 metaAttempted 包含失败请求，不能当作已补齐。
    #[serde(skip)]
    pub meta_requested_at: BTreeMap<String, std::time::Instant>,
    pub last_accessed_ms: u64,
    /// 脚本 KV / 元数据有改动、尚未落盘。
    #[serde(skip)]
    pub dirty: bool,
}

impl InstanceState {
    pub fn merged_settings(&self, fields: &[SettingsField]) -> BTreeMap<String, Value> {
        let mut out = BTreeMap::new();
        for field in fields {
            let value = self.settings.get(&field.key).cloned().unwrap_or_else(|| field.default.clone());
            out.insert(field.key.clone(), value);
        }
        // 保留用户额外键（脚本自行扩展时也能读到）
        for (key, value) in &self.settings {
            out.entry(key.clone()).or_insert_with(|| value.clone());
        }
        out
    }

    pub fn set_setting(&mut self, key: String, value: Value) {
        self.settings.insert(key, value);
    }

    pub fn store_get(&self, key: &str) -> Option<String> {
        self.store.get(key).cloned()
    }

    pub fn store_set(&mut self, key: String, value: String) -> Result<()> {
        if key.len() > 1024 {
            return Err(store_error("存储键过长"));
        }
        let mut next = self.store.clone();
        next.insert(key.clone(), value);
        let total: usize = next.iter().map(|(k, v)| k.len() + v.len()).sum();
        if total > MAX_STORE_BYTES {
            return Err(store_error("脚本存储超过 5 MiB 上限"));
        }
        self.store = next;
        self.dirty = true;
        Ok(())
    }

    pub fn store_remove(&mut self, key: &str) {
        if self.store.remove(key).is_some() {
            self.dirty = true;
        }
    }
}

fn store_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "STORE_LIMIT".into(),
        message: message.to_string(),
        retryable: false,
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub fn root(data_dir: &str) -> PathBuf {
    Path::new(data_dir.trim()).join(STORE_SUBDIR)
}

pub fn assets_dir(data_dir: &str) -> PathBuf {
    root(data_dir).join("assets")
}

pub fn instances_dir(data_dir: &str) -> PathBuf {
    root(data_dir).join("instances")
}

pub fn staging_dir(data_dir: &str) -> PathBuf {
    root(data_dir).join("staging")
}

/// 把任意 id 映射成安全目录名：`[A-Za-z0-9_-]{1,96}` 原样，其它用 SHA-256 派生。
pub fn safe_name(id: &str) -> String {
    let valid = !id.is_empty()
        && id.len() <= 96
        && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_');
    if valid {
        return id.to_string();
    }
    let hash = sha256_hex(id.as_bytes());
    format!("h-{}", &hash[..32])
}

pub fn asset_dir(data_dir: &str, asset_id: &str) -> PathBuf {
    assets_dir(data_dir).join(safe_name(asset_id))
}

pub fn instance_dir(data_dir: &str, instance_id: &str) -> PathBuf {
    instances_dir(data_dir).join(safe_name(instance_id))
}

pub fn stage_dir(data_dir: &str, stage_id: &str) -> PathBuf {
    staging_dir(data_dir).join(safe_name(stage_id))
}

pub fn manifest_path(data_dir: &str, asset_id: &str) -> PathBuf {
    asset_dir(data_dir, asset_id).join("manifest.json")
}

pub fn package_path(data_dir: &str, asset_id: &str) -> PathBuf {
    asset_dir(data_dir, asset_id).join("package.bin")
}

pub fn state_path(data_dir: &str, instance_id: &str) -> PathBuf {
    instance_dir(data_dir, instance_id).join("state.json")
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let digest = Sha256::digest(bytes);
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn ensure_private_dir(path: &Path) -> Result<()> {
    fs::create_dir_all(path).map_err(|err| MediaError::Other(format!("无法创建私有存储目录：{err}")))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o700));
    }
    Ok(())
}

pub fn write_atomic(path: &Path, bytes: &[u8]) -> Result<()> {
    let Some(parent) = path.parent() else {
        return Err(MediaError::Other("存储路径无效".into()));
    };
    ensure_private_dir(parent)?;
    static SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp = parent.join(format!(
        ".{}.{}.{}.tmp",
        path.file_name().and_then(|n| n.to_str()).unwrap_or("file"),
        std::process::id(),
        seq
    ));
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        use std::io::Write;
        let mut file = fs::OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .mode(0o600)
            .open(&tmp)
            .map_err(|err| MediaError::Other(format!("无法写入临时文件：{err}")))?;
        if let Err(err) = file.write_all(bytes) {
            let _ = fs::remove_file(&tmp);
            return Err(MediaError::Other(format!("写入失败：{err}")));
        }
    }
    #[cfg(not(unix))]
    {
        if let Err(err) = fs::write(&tmp, bytes) {
            let _ = fs::remove_file(&tmp);
            return Err(MediaError::Other(format!("写入失败：{err}")));
        }
    }
    if path.exists() {
        let _ = fs::remove_file(path);
    }
    if let Err(err) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(MediaError::Other(format!("原子替换失败：{err}")));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

pub fn write_json<T: Serialize>(path: &Path, value: &T) -> Result<()> {
    let bytes = serde_json::to_vec(value).map_err(|_| MediaError::Other("存储序列化失败".into()))?;
    write_atomic(path, &bytes)
}

pub fn read_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Result<T> {
    let bytes = fs::read(path).map_err(|err| MediaError::Other(format!("读取私有存储失败：{err}")))?;
    serde_json::from_slice(&bytes).map_err(|_| MediaError::Other("私有存储内容损坏".into()))
}

pub fn read_manifest(data_dir: &str, asset_id: &str) -> Result<AssetManifest> {
    read_json(&manifest_path(data_dir, asset_id))
}

pub fn write_manifest(data_dir: &str, manifest: &AssetManifest) -> Result<()> {
    write_json(&manifest_path(data_dir, &manifest.asset_id), manifest)
}

pub fn read_package(data_dir: &str, asset_id: &str) -> Result<Vec<u8>> {
    let path = package_path(data_dir, asset_id);
    let metadata = fs::metadata(&path).map_err(|_| MediaError::Custom {
        code: "ASSET_MISSING".into(),
        message: "本机没有这个自定义源的内容包（可能来自其他设备的配置同步）".into(),
        retryable: false,
    })?;
    if metadata.len() as usize > crate::custom::crypto::MAX_PLAIN_BYTES + crate::custom::crypto::HEADER_LEN + crate::custom::crypto::TAG_LEN {
        return Err(MediaError::Custom {
            code: "PACKAGE_TOO_LARGE".into(),
            message: "自定义源内容包超过大小上限".into(),
            retryable: false,
        });
    }
    fs::read(&path).map_err(|_| MediaError::Other("读取自定义源内容包失败".into()))
}

pub fn write_package(data_dir: &str, asset_id: &str, bytes: &[u8]) -> Result<()> {
    let path = package_path(data_dir, asset_id);
    // 保留旧版本用于回滚；只有成功写入新包后才替换。
    let prev = asset_dir(data_dir, asset_id).join("package.prev");
    if path.exists() {
        let _ = fs::copy(&path, &prev);
    }
    write_atomic(&path, bytes)
}

pub fn has_asset(data_dir: &str, asset_id: &str) -> bool {
    manifest_path(data_dir, asset_id).exists() && package_path(data_dir, asset_id).exists()
}

pub fn list_assets(data_dir: &str) -> Vec<AssetManifest> {
    let mut out = Vec::new();
    let dir = assets_dir(data_dir);
    let Ok(entries) = fs::read_dir(dir) else { return out };
    for entry in entries.flatten() {
        let manifest = entry.path().join("manifest.json");
        if let Ok(text) = fs::read(&manifest) {
            if let Ok(item) = serde_json::from_slice::<AssetManifest>(&text) {
                out.push(item);
            }
        }
    }
    out
}

pub fn remove_asset(data_dir: &str, asset_id: &str) -> Result<()> {
    let dir = asset_dir(data_dir, asset_id);
    if dir.exists() {
        fs::remove_dir_all(&dir).map_err(|err| MediaError::Other(format!("删除资产失败：{err}")))?;
    }
    Ok(())
}

pub fn asset_in_use(data_dir: &str, asset_id: &str) -> bool {
    // 由调用方传入实例 id 列表检查更准确；这里只做磁盘状态文件扫描。
    let dir = instances_dir(data_dir);
    let Ok(entries) = fs::read_dir(dir) else { return false };
    for entry in entries.flatten() {
        let path = entry.path().join("asset.txt");
        if let Ok(text) = fs::read_to_string(path) {
            if text.trim() == asset_id {
                return true;
            }
        }
    }
    false
}

pub fn bind_instance_asset(data_dir: &str, instance_id: &str, asset_id: &str) -> Result<()> {
    let dir = instance_dir(data_dir, instance_id);
    ensure_private_dir(&dir)?;
    write_atomic(&dir.join("asset.txt"), asset_id.as_bytes())
}

pub fn instance_asset_id(data_dir: &str, instance_id: &str) -> Option<String> {
    fs::read_to_string(instance_dir(data_dir, instance_id).join("asset.txt"))
        .ok()
        .map(|text| text.trim().to_string())
        .filter(|text| !text.is_empty())
}

pub fn delete_instance(data_dir: &str, instance_id: &str) -> Result<()> {
    let dir = instance_dir(data_dir, instance_id);
    if dir.exists() {
        fs::remove_dir_all(&dir).map_err(|err| MediaError::Other(format!("删除实例失败：{err}")))?;
    }
    Ok(())
}

pub fn load_state(data_dir: &str, instance_id: &str) -> Result<InstanceState> {
    let path = state_path(data_dir, instance_id);
    if !path.exists() {
        return Ok(InstanceState::default());
    }
    read_json(&path)
}

pub fn save_state(data_dir: &str, instance_id: &str, state: &InstanceState) -> Result<()> {
    let dir = instance_dir(data_dir, instance_id);
    ensure_private_dir(&dir)?;
    write_json(&path_in_dir(&dir, "state.json"), state)
}

fn path_in_dir(dir: &Path, name: &str) -> PathBuf {
    dir.join(name)
}

// —— 暂存 ——

pub fn create_stage(
    data_dir: &str,
    package: &[u8],
    manifest: &AssetManifest,
    input_name: &str,
    needs_key: bool,
) -> Result<StagingMeta> {
    cleanup_stages(data_dir);
    let mut nonce = [0u8; 12];
    getrandom::fill(&mut nonce).map_err(|_| MediaError::Other("随机源不可用".into()))?;
    let stage_id = format!("st-{}", base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(nonce));
    let dir = stage_dir(data_dir, &stage_id);
    ensure_private_dir(&dir)?;
    write_atomic(&dir.join("package.bin"), package)?;
    let meta = StagingMeta {
        stage_id: stage_id.clone(),
        manifest: manifest.clone(),
        created_at_ms: now_ms(),
        input_name: input_name.to_string(),
        needs_key,
        warehouse_parent: Vec::new(),
    };
    write_json(&dir.join("meta.json"), &meta)?;
    Ok(meta)
}

pub fn read_stage(data_dir: &str, stage_id: &str) -> Result<(StagingMeta, Vec<u8>)> {
    let dir = stage_dir(data_dir, stage_id);
    let meta: StagingMeta = read_json(&dir.join("meta.json"))?;
    let package = fs::read(dir.join("package.bin"))
        .map_err(|_| MediaError::Other("暂存包不存在或已过期".into()))?;
    Ok((meta, package))
}

pub fn write_stage_meta(data_dir: &str, meta: &StagingMeta) -> Result<()> {
    let dir = stage_dir(data_dir, &meta.stage_id);
    write_json(&dir.join("meta.json"), meta)
}

pub fn delete_stage(data_dir: &str, stage_id: &str) {
    let dir = stage_dir(data_dir, stage_id);
    if dir.exists() {
        let _ = fs::remove_dir_all(dir);
    }
}

pub fn cleanup_stages(data_dir: &str) {
    let dir = staging_dir(data_dir);
    let Ok(entries) = fs::read_dir(&dir) else { return };
    let now = now_ms();
    for entry in entries.flatten() {
        let path = entry.path();
        let meta_path = path.join("meta.json");
        let keep = fs::read(&meta_path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<StagingMeta>(&bytes).ok())
            .map(|meta| now.saturating_sub(meta.created_at_ms) < STAGE_TTL_MS)
            .unwrap_or(false);
        if !keep {
            let _ = fs::remove_dir_all(&path);
        }
    }
}

/// 从 manifest 的权限/域名生成运行时策略所需主机列表。
pub fn manifest_hosts(manifest: &AssetManifest) -> Vec<String> {
    let mut out = manifest.allowed_hosts.clone();
    for domain in &manifest.permissions.domains {
        if !out.iter().any(|item| item.eq_ignore_ascii_case(domain)) {
            out.push(domain.clone());
        }
    }
    out
}

/// 从默认值 + 保存值里挑出字符串/数值设置（给脚本 ctx.settings）。
pub fn settings_json(instance: &InstanceState, fields: &[SettingsField]) -> Value {
    let merged = instance.merged_settings(fields);
    serde_json::to_value(merged).unwrap_or(Value::Null)
}

/// 取 manifest 里可用于 UI 的非敏感展示摘要（不包含订阅原址 / 密钥）。
pub fn public_manifest(manifest: &AssetManifest) -> Value {
    let mut out = serde_json::json!({
        "assetId": manifest.asset_id,
        "format": manifest.format,
        "displayName": manifest.display_name,
        "version": manifest.version,
        "author": manifest.author,
        "definitionId": manifest.definition_id,
        "api": manifest.api,
        "requires": manifest.requires,
        "allowHttpDeclared": manifest.allow_http_declared,
        "permissions": manifest.permissions,
        "fingerprint": manifest.fingerprint,
        "encrypted": manifest.encrypted,
        "signaturePresent": manifest.signature_present,
        "trust": manifest.trust,
        "settingsFields": manifest.settings_fields,
        "allowedHosts": manifest.allowed_hosts,
        "fetchedAtMs": manifest.fetched_at_ms,
        "etag": manifest.etag,
        "lastModified": manifest.last_modified,
    });
    if let Some(icon) = &manifest.icon_png {
        out["iconPng"] = Value::String(icon.clone());
    }
    out
}
