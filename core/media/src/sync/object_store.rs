//! P3 图片对象库的本地队列、元数据引用与 LRU 缓存。
//!
//! 远端对象位于 `sync/v2/objects/<objectId>`（加密由 `v2` 负责）。这里只管理：
//! - 已采用图片的待上传队列（按原始内容 sha256 去重）；
//! - 本地内容哈希 → objectId 映射，供 `catalog` 导出时写可移植引用；
//! - 按对象 ID 落盘的本地缓存与 LRU 淘汰。

use super::{SyncError, state};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::fmt::Write as _;
use std::fs;
use std::path::{Path, PathBuf};

pub const MAX_OBJECT_BYTES: usize = 8 * 1024 * 1024;
pub const DEFAULT_CACHE_BYTES: u64 = 128 * 1024 * 1024;
const CACHE_DIR: &str = "object-cache";
const QUEUE_FILE: &str = "object-queue.json";
const MAP_FILE: &str = "object-map.json";
const PATHS_FILE: &str = "object-paths.json";
const CACHE_INDEX_FILE: &str = "object-cache.json";

/// 本地对象缓存索引/文件的进程内互斥：多个海报并发下载时会同时命中/写入
/// `object-cache.json`，串行化本地读写，但远端下载本体仍可并行。
static CACHE_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());
fn lock_cache() -> std::sync::MutexGuard<'static, ()> {
    CACHE_LOCK.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct ObjectInfo {
    pub object_id: String,
    pub mime: String,
    pub size: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
}

impl Default for ObjectInfo {
    fn default() -> Self {
        Self { object_id: String::new(), mime: String::new(), size: 0, width: None, height: None }
    }
}

impl ObjectInfo {
    pub fn to_ref(&self) -> Value {
        let mut value = json!({
            "objectId": self.object_id,
            "mime": self.mime,
            "size": self.size,
        });
        if let Some(width) = self.width {
            value["width"] = json!(width);
        }
        if let Some(height) = self.height {
            value["height"] = json!(height);
        }
        value
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct QueueItem {
    pub sha256: String,
    pub path: String,
    pub mime: String,
    pub size: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct PathCacheEntry {
    mtime_ms: i64,
    size: u64,
    sha256: String,
    mime: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    height: Option<u32>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct MapFile {
    objects: BTreeMap<String, ObjectInfo>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct QueueFile {
    items: BTreeMap<String, QueueItem>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct PathsFile {
    paths: BTreeMap<String, PathCacheEntry>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct CacheEntry {
    size: u64,
    #[serde(skip_serializing_if = "String::is_empty")]
    mime: String,
    last_used: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct CacheIndex {
    seq: u64,
    max_bytes: u64,
    objects: BTreeMap<String, CacheEntry>,
}

fn sync_dir(data_dir: &Path) -> PathBuf {
    data_dir.join("sync")
}

fn read_json<T: for<'de> Deserialize<'de> + Default>(path: &Path) -> T {
    fs::read(path)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn write_json<T: Serialize>(path: &Path, value: &T) -> Result<(), SyncError> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|_| SyncError::internal("无法创建对象同步目录"))?;
    }
    let bytes = serde_json::to_vec(value).map_err(|_| SyncError::internal("对象状态序列化失败"))?;
    state::write_atomic(path, &bytes)
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for byte in digest {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

pub fn mime_for(path_or_ext: &str) -> String {
    let lower = path_or_ext.to_ascii_lowercase();
    if lower.ends_with(".png") {
        "image/png".to_owned()
    } else if lower.ends_with(".webp") {
        "image/webp".to_owned()
    } else if lower.ends_with(".gif") {
        "image/gif".to_owned()
    } else if lower.ends_with(".avif") {
        "image/avif".to_owned()
    } else {
        "image/jpeg".to_owned()
    }
}

/// 只解析常见头部的宽高；读不出来不阻塞同步。
pub fn image_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    if bytes.len() >= 24 && bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        let width = u32::from_be_bytes(bytes[16..20].try_into().ok()?);
        let height = u32::from_be_bytes(bytes[20..24].try_into().ok()?);
        return (width > 0 && height > 0).then_some((width, height));
    }
    if bytes.len() >= 10 && (bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a")) {
        let width = u16::from_le_bytes(bytes[6..8].try_into().ok()?) as u32;
        let height = u16::from_le_bytes(bytes[8..10].try_into().ok()?) as u32;
        return (width > 0 && height > 0).then_some((width, height));
    }
    if bytes.len() >= 4 && bytes[0] == 0xFF && bytes[1] == 0xD8 {
        let mut index = 2usize;
        while index + 4 <= bytes.len() {
            if bytes[index] != 0xFF {
                index += 1;
                continue;
            }
            let mut marker = bytes[index + 1];
            while marker == 0xFF && index + 2 < bytes.len() {
                index += 1;
                marker = bytes[index + 1];
            }
            index += 2;
            if matches!(marker, 0xD8 | 0xD9 | 0x01 | 0xD0..=0xD7) {
                continue;
            }
            if index + 2 > bytes.len() {
                break;
            }
            let length = u16::from_be_bytes(bytes[index..index + 2].try_into().ok()?) as usize;
            if matches!(marker, 0xC0..=0xC3 | 0xC5..=0xC7 | 0xC9..=0xCB | 0xCD..=0xCF)
                && index + 7 <= bytes.len()
            {
                let height = u16::from_be_bytes(bytes[index + 3..index + 5].try_into().ok()?) as u32;
                let width = u16::from_be_bytes(bytes[index + 5..index + 7].try_into().ok()?) as u32;
                return (width > 0 && height > 0).then_some((width, height));
            }
            if length < 2 {
                break;
            }
            index += length;
        }
        return None;
    }
    if bytes.len() >= 30 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        if &bytes[12..16] == b"VP8X" {
            let width = 1 + (bytes[24] as u32 | (bytes[25] as u32) << 8 | (bytes[26] as u32) << 16);
            let height = 1 + (bytes[27] as u32 | (bytes[28] as u32) << 8 | (bytes[29] as u32) << 16);
            return (width > 0 && height > 0).then_some((width, height));
        }
        if &bytes[12..16] == b"VP8 " && bytes.len() >= 30 && bytes[23..26] == [0x9d, 0x01, 0x2a] {
            let width = (u16::from_le_bytes(bytes[26..28].try_into().ok()?) & 0x3fff) as u32;
            let height = (u16::from_le_bytes(bytes[28..30].try_into().ok()?) & 0x3fff) as u32;
            return (width > 0 && height > 0).then_some((width, height));
        }
        if &bytes[12..16] == b"VP8L" && bytes.len() >= 25 && bytes[20] == 0x2f {
            let bits = u32::from_le_bytes(bytes[21..25].try_into().ok()?);
            let width = (bits & 0x3fff) + 1;
            let height = ((bits >> 14) & 0x3fff) + 1;
            return (width > 0 && height > 0).then_some((width, height));
        }
    }
    None
}

pub(crate) fn is_valid_object_id(id: &str) -> bool {
    id.len() == 64 && crate::sync::package::is_sha256_hex(id)
}

/// 远端详情只允许 http(s) 图片地址；本地路径、file://、javascript: 和数据 URI 一并拒绝。
pub(crate) fn is_remote_image_url(value: &str) -> bool {
    let value = value.trim();
    let rest = value
        .strip_prefix("https://")
        .or_else(|| value.strip_prefix("http://"));
    let Some(rest) = rest else { return false };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    !authority.is_empty()
        && !authority.contains(['@', ' ', '\t', '\r', '\n', '\\'])
        && !value.chars().any(|ch| ch.is_control() || ch.is_whitespace())
}

fn canonical_file_under(data_dir: &Path, candidate: &Path) -> Option<PathBuf> {
    let base = fs::canonicalize(data_dir).ok()?;
    let canon = fs::canonicalize(candidate).ok()?;
    if !canon.starts_with(&base) || !canon.is_file() {
        return None;
    }
    Some(canon)
}

fn resolve_local(data_dir: &Path, raw: &str) -> Option<PathBuf> {
    let value = raw.trim();
    if value.is_empty()
        || value.starts_with("file:")
        || value.starts_with("http://")
        || value.starts_with("https://")
        || value.starts_with("syncobj:")
        || value.starts_with("catalog/")
        || value.starts_with("catalog-still/")
    {
        return None;
    }
    let path = Path::new(value);
    if path
        .components()
        .any(|component| matches!(component, std::path::Component::ParentDir))
    {
        return None;
    }
    let full = if path.is_absolute() {
        path.to_path_buf()
    } else {
        data_dir.join(path)
    };
    canonical_file_under(data_dir, &full)
}

fn looks_like_image(bytes: &[u8]) -> bool {
    bytes.starts_with(b"\x89PNG\r\n\x1a\n")
        || (bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF)
        || bytes.starts_with(b"GIF87a")
        || bytes.starts_with(b"GIF89a")
        || (bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP")
        || (bytes.len() >= 12 && &bytes[4..8] == b"ftyp" && (&bytes[8..12] == b"avif" || &bytes[8..12] == b"avis"))
}

/// 仅允许 data_dir 内的真实文件进入对象上传队列（供 flush_objects 读取）。
pub(crate) fn queue_local_file(data_dir: &Path, raw: &str) -> Option<PathBuf> {
    resolve_local(data_dir, raw)
}

/// 登记一张本地已采用图片：上传过的返回对象引用；没上传的进入待上传队列。
/// 同一路径 mtime/size 未变时不重复读文件。
pub fn register_local_image(
    data_dir: &Path,
    path: &Path,
    object_id_for: Option<&dyn Fn(&[u8]) -> String>,
) -> Result<Option<ObjectInfo>, SyncError> {
    let Some(path) = canonical_file_under(data_dir, path) else {
        return Ok(None);
    };
    let metadata = match fs::metadata(&path) {
        Ok(metadata) if metadata.is_file() => metadata,
        _ => return Ok(None),
    };
    let size = metadata.len();
    if size == 0 || size > MAX_OBJECT_BYTES as u64 {
        return Ok(None);
    }
    let mtime_ms = metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or(0);
    let path_key = path.to_string_lossy().into_owned();
    let paths_path = sync_dir(data_dir).join(PATHS_FILE);
    let mut paths: PathsFile = read_json(&paths_path);
    let cached = paths.paths.get(&path_key).filter(|entry| entry.size == size && entry.mtime_ms == mtime_ms);
    let (sha256, mime, width, height) = if let Some(entry) = cached {
        (entry.sha256.clone(), entry.mime.clone(), entry.width, entry.height)
    } else {
        let Ok(bytes) = fs::read(&path) else { return Ok(None) };
        if bytes.is_empty() || bytes.len() > MAX_OBJECT_BYTES || !looks_like_image(&bytes) {
            return Ok(None);
        }
        let sha = sha256_hex(&bytes);
        let mime = mime_for(&path_key);
        let (width, height) = match image_dimensions(&bytes) {
            Some((width, height)) => (Some(width), Some(height)),
            None => (None, None),
        };
        paths.paths.insert(
            path_key.clone(),
            PathCacheEntry {
                mtime_ms,
                size,
                sha256: sha.clone(),
                mime: mime.clone(),
                width,
                height,
            },
        );
        write_json(&paths_path, &paths)?;
        (sha, mime, width, height)
    };
    let map_path = sync_dir(data_dir).join(MAP_FILE);
    let mut map: MapFile = read_json(&map_path);
    let known = map.objects.get(&sha256).cloned();
    let had_known = known.is_some();
    let info = if let Some(info) = known {
        Some(info)
    } else if let Some(object_id_for) = object_id_for {
        let Ok(bytes) = fs::read(&path) else { return Ok(None) };
        let object_id = object_id_for(&bytes);
        let info = ObjectInfo {
            object_id,
            mime: mime.clone(),
            size,
            width,
            height,
        };
        map.objects.insert(sha256.clone(), info.clone());
        write_json(&map_path, &map)?;
        Some(info)
    } else {
        None
    };
    if !had_known {
        // 首次计算对象 ID（或尚未上传）都入队；导出立刻写引用、后台上传本体，
        // 不再等下一次同步才补引用。已登记在 map 且队列已清空则视为已上传。
        let queue_path = sync_dir(data_dir).join(QUEUE_FILE);
        let mut queue: QueueFile = read_json(&queue_path);
        if !queue.items.contains_key(&sha256) {
            queue.items.insert(
                sha256.clone(),
                QueueItem {
                    sha256,
                    path: path_key,
                    mime,
                    size,
                    width,
                    height,
                },
            );
            write_json(&queue_path, &queue)?;
        }
    }
    Ok(info)
}

/// 根据已上传映射给 details 注入可移植对象引用，并移除本机绝对图片路径。
pub fn portable_details(
    data_dir: &Path,
    details_text: &str,
    poster_path: Option<&str>,
) -> String {
    portable_details_with(data_dir, details_text, poster_path, None)
}

/// 与 [`portable_details`] 相同，但已知同步命名空间时可当场算出对象 ID 并写入引用，
/// 同时入队等待低优先级上传，避免首次同步把海报引用整段丢掉。
pub fn portable_details_with(
    data_dir: &Path,
    details_text: &str,
    poster_path: Option<&str>,
    object_id_for: Option<&dyn Fn(&[u8]) -> String>,
) -> String {
    let mut value: Value = serde_json::from_str(details_text).unwrap_or_else(|_| json!({}));
    let object = match value.as_object_mut() {
        Some(object) => object,
        None => return sanitize_plain(details_text),
    };
    let inject = |object: &mut serde_json::Map<String, Value>, key: &str, field: &str, path: &str| {
        object.remove(field);
        // 本机存在新路径时，旧对象引用不再代表当前选择。
        object.remove(key);
        let Some(full) = resolve_local(data_dir, path) else {
            return;
        };
        let reference = register_local_image(data_dir, &full, object_id_for).ok().flatten();
        if let Some(info) = reference {
            object.insert(key.to_owned(), info.to_ref());
        }
    };
    let fields: Vec<(String, String)> = object
        .iter()
        .filter_map(|(key, _value)| match key.as_str() {
            "poster" | "backdrop" | "still" => Some((format!("{key}Object"), key.clone())),
            _ => None,
        })
        .collect();
    for (reference_key, field) in fields {
        if let Some(path) = object.get(&field).and_then(Value::as_str).map(str::to_owned) {
            if !is_remote_image_url(&path) {
                inject(object, &reference_key, &field, &path);
            }
        }
    }
    for key in ["posterObject", "backdropObject", "stillObject"] {
        if !object.get(key).is_some_and(|value| {
            value
                .get("objectId")
                .and_then(Value::as_str)
                .is_some_and(is_valid_object_id)
        }) {
            object.remove(key);
        }
    }
    if let Some(poster) = poster_path {
        if !poster.trim().is_empty() && !is_remote_image_url(poster) {
            object.remove("poster");
            object.remove("posterObject");
            inject(object, "posterObject", "poster", poster);
        }
    }
    clean_in_place(&mut value);
    serialize_clean(value)
}

fn clean_in_place(value: &mut Value) {
    match value {
        Value::Object(map) => {
            map.retain(|key, value| {
                let image_field = matches!(key.as_str(), "poster" | "backdrop" | "still");
                if image_field {
                    return value.as_str().is_some_and(is_remote_image_url);
                }
                let object_ref = key.ends_with("Object");
                if object_ref {
                    let valid_id = value
                        .get("objectId")
                        .and_then(Value::as_str)
                        .is_some_and(is_valid_object_id);
                    if !valid_id {
                        return false;
                    }
                }
                true
            });
            for child in map.values_mut() {
                clean_in_place(child);
            }
        }
        Value::Array(items) => items.iter_mut().for_each(clean_in_place),
        _ => {}
    }
}

fn serialize_clean(value: Value) -> String {
    serde_json::to_string(&value).unwrap_or_else(|_| "{}".to_owned())
}

fn sanitize_plain(text: &str) -> String {
    let Ok(mut value) = serde_json::from_str::<Value>(text) else {
        return text.to_owned();
    };
    clean_in_place(&mut value);
    serialize_clean(value)
}

/// 清理远端 details 中的本机路径、非法图片 URL 和残缺对象引用（不触碰本机文件）。
pub fn clean_details(_data_dir: &Path, text: &str) -> String {
    let Ok(mut value) = serde_json::from_str::<Value>(text) else {
        return "{}".to_owned();
    };
    clean_in_place(&mut value);
    serialize_clean(value)
}

/// 换口令轮换命名空间后，递归替换 JSON 中的旧 `objectId`（含 JSON 字符串里的 details）。
pub(crate) fn replace_object_ids_value(
    value: &mut Value,
    mapping: &BTreeMap<String, String>,
) {
    match value {
        Value::Object(map) => {
            for (key, child) in map.iter_mut() {
                if key == "objectId" {
                    if let Some(old) = child.as_str() {
                        if let Some(new) = mapping.get(old) {
                            *child = Value::String(new.clone());
                        }
                    }
                    continue;
                }
                replace_object_ids_value(child, mapping);
            }
        }
        Value::Array(items) => items.iter_mut().for_each(|item| replace_object_ids_value(item, mapping)),
        Value::String(text) if text.trim_start().starts_with('{') => {
            if let Ok(mut parsed) = serde_json::from_str::<Value>(text) {
                replace_object_ids_value(&mut parsed, mapping);
                if let Ok(serialized) = serde_json::to_string(&parsed) {
                    *text = serialized;
                }
            }
        }
        _ => {}
    }
}

/// 把本机对象映射与缓存中的旧 objectId 更新到新命名空间。
pub(crate) fn apply_object_id_remap(
    data_dir: &Path,
    mapping: &BTreeMap<String, String>,
) -> Result<(), SyncError> {
    let _cache = lock_cache();
    if mapping.is_empty() {
        return Ok(());
    }
    let map_path = sync_dir(data_dir).join(MAP_FILE);
    let mut map: MapFile = read_json(&map_path);
    for info in map.objects.values_mut() {
        if let Some(new) = mapping.get(&info.object_id) {
            info.object_id = new.clone();
        }
    }
    write_json(&map_path, &map)?;
    let index_path = sync_dir(data_dir).join(CACHE_INDEX_FILE);
    let mut index: CacheIndex = read_json(&index_path);
    let cache_dir = sync_dir(data_dir).join(CACHE_DIR);
    let mut changed_index = false;
    for old in mapping.keys() {
        let path = cache_dir.join(old);
        if fs::remove_file(&path).is_ok() {
            changed_index = true;
        }
        if index.objects.remove(old).is_some() {
            changed_index = true;
        }
    }
    if changed_index {
        let _ = write_json(&index_path, &index);
    }
    Ok(())
}

pub fn queue_items(data_dir: &Path) -> Vec<QueueItem> {
    let queue: QueueFile = read_json(&sync_dir(data_dir).join(QUEUE_FILE));
    queue.items.into_values().collect()
}

pub fn queue_len(data_dir: &Path) -> usize {
    queue_items(data_dir).len()
}

pub fn mark_uploaded(data_dir: &Path, item: &QueueItem, info: &ObjectInfo) -> Result<(), SyncError> {
    let map_path = sync_dir(data_dir).join(MAP_FILE);
    let mut map: MapFile = read_json(&map_path);
    map.objects.insert(item.sha256.clone(), info.clone());
    write_json(&map_path, &map)?;
    let queue_path = sync_dir(data_dir).join(QUEUE_FILE);
    let mut queue: QueueFile = read_json(&queue_path);
    if queue.items.remove(&item.sha256).is_some() {
        write_json(&queue_path, &queue)?;
    }
    Ok(())
}

pub fn remove_from_queue(data_dir: &Path, sha256: &str) {
    let queue_path = sync_dir(data_dir).join(QUEUE_FILE);
    let mut queue: QueueFile = read_json(&queue_path);
    if queue.items.remove(sha256).is_some() {
        let _ = write_json(&queue_path, &queue);
    }
}

pub fn object_map(data_dir: &Path) -> BTreeMap<String, ObjectInfo> {
    read_json::<MapFile>(&sync_dir(data_dir).join(MAP_FILE)).objects
}

pub fn cached_path(data_dir: &Path, object_id: &str) -> Option<PathBuf> {
    if !is_valid_object_id(object_id) {
        return None;
    }
    let path = sync_dir(data_dir).join(CACHE_DIR).join(object_id);
    path.is_file().then_some(path)
}

/// 把解密后的对象写入本地缓存并维护 LRU；超过上限淘汰最久未用的。
pub fn cache_put(
    data_dir: &Path,
    object_id: &str,
    bytes: &[u8],
    mime: &str,
    max_bytes: Option<u64>,
) -> Result<PathBuf, SyncError> {
    let _cache = lock_cache();
    if !is_valid_object_id(object_id) {
        return Err(SyncError::invalid_argument("objectId 无效"));
    }
    let dir = sync_dir(data_dir).join(CACHE_DIR);
    fs::create_dir_all(&dir).map_err(|_| SyncError::internal("无法创建对象缓存目录"))?;
    let index_path = sync_dir(data_dir).join(CACHE_INDEX_FILE);
    let mut index: CacheIndex = read_json(&index_path);
    if let Some(limit) = max_bytes.filter(|limit| *limit > 0) {
        index.max_bytes = limit;
    }
    if index.max_bytes == 0 {
        index.max_bytes = DEFAULT_CACHE_BYTES;
    }
    if bytes.len() as u64 > index.max_bytes {
        return Err(SyncError::too_large("对象超过缓存上限"));
    }
    let path = dir.join(object_id);
    state::write_atomic(&path, bytes)?;
    index.seq = index.seq.saturating_add(1);
    index.objects.insert(
        object_id.to_owned(),
        CacheEntry { size: bytes.len() as u64, mime: mime.to_owned(), last_used: index.seq },
    );
    let mut total: u64 = index.objects.values().map(|entry| entry.size).sum();
    while total > index.max_bytes {
        let Some((oldest_id, oldest)) = index
            .objects
            .iter()
            .min_by_key(|(_, entry)| entry.last_used)
            .map(|(id, entry)| (id.clone(), entry.clone()))
        else {
            break;
        };
        if oldest_id == object_id {
            let _ = fs::remove_file(&path);
            index.objects.remove(&oldest_id);
            let _ = write_json(&index_path, &index);
            return Err(SyncError::too_large("对象超过缓存上限"));
        }
        let _ = fs::remove_file(dir.join(&oldest_id));
        index.objects.remove(&oldest_id);
        total = total.saturating_sub(oldest.size);
    }
    write_json(&index_path, &index)?;
    Ok(path)
}

/// 取本地缓存并刷新 LRU 记录。
pub fn cache_touch(data_dir: &Path, object_id: &str) -> Result<Option<PathBuf>, SyncError> {
    let _cache = lock_cache();
    let Some(path) = cached_path(data_dir, object_id) else {
        return Ok(None);
    };
    let index_path = sync_dir(data_dir).join(CACHE_INDEX_FILE);
    let mut index: CacheIndex = read_json(&index_path);
    index.seq = index.seq.saturating_add(1);
    if let Some(entry) = index.objects.get_mut(object_id) {
        entry.last_used = index.seq;
    } else {
        let size = fs::metadata(&path).map(|meta| meta.len()).unwrap_or(0);
        index.objects.insert(
            object_id.to_owned(),
            CacheEntry { size, mime: String::new(), last_used: index.seq },
        );
    }
    let _ = write_json(&index_path, &index);
    Ok(Some(path))
}

pub fn cache_info(data_dir: &Path, object_id: &str) -> Option<ComparisonInfo> {
    let _cache = lock_cache();
    let index: CacheIndex = read_json(&sync_dir(data_dir).join(CACHE_INDEX_FILE));
    let entry = index.objects.get(object_id)?;
    Some(ComparisonInfo { size: entry.size, mime: entry.mime.clone() })
}

pub struct ComparisonInfo {
    pub size: u64,
    pub mime: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queue_deduplicates_by_content_and_evicts_lru() {
        let dir = tempfile::tempdir().unwrap();
        let img = dir.path().join("poster.jpg");
        fs::write(&img, b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x02\x03").unwrap();
        assert!(register_local_image(dir.path(), &img, None).unwrap().is_none());
        assert!(register_local_image(dir.path(), &img, None).unwrap().is_none());
        let queue = queue_items(dir.path());
        assert_eq!(queue.len(), 1);
        let item = &queue[0];
        assert_eq!(item.mime, "image/jpeg");
        let info = ObjectInfo {
            object_id: "a".repeat(64),
            mime: item.mime.clone(),
            size: item.size,
            width: None,
            height: None,
        };
        mark_uploaded(dir.path(), item, &info).unwrap();
        assert!(queue_items(dir.path()).is_empty());
        let after = register_local_image(dir.path(), &img, None).unwrap().unwrap();
        assert_eq!(after.object_id, info.object_id);

        cache_put(dir.path(), &"1".repeat(64), &[1; 8], "image/jpeg", Some(12)).unwrap();
        cache_put(dir.path(), &"2".repeat(64), &[2; 8], "image/jpeg", Some(12)).unwrap();
        assert!(cached_path(dir.path(), &"1".repeat(64)).is_none());
        assert!(cached_path(dir.path(), &"2".repeat(64)).is_some());
    }

    #[test]
    fn strips_windows_paths_and_rejects_oversized_cache() {
        let dir = tempfile::tempdir().unwrap();
        let details = r#"{"poster":"C:\\Users\\me\\poster.jpg","backdrop":"\\\\server\\share\\back.jpg","title":"x"}"#;
        let portable = portable_details(dir.path(), details, None);
        assert!(!portable.contains("Users"));
        assert!(!portable.contains("server"));
        assert!(portable.contains("title"));

        let id = "9".repeat(64);
        let err = cache_put(dir.path(), &id, &[1; 16], "image/jpeg", Some(4)).unwrap_err();
        assert_eq!(err.code, super::super::ErrorCode::TooLarge);
        assert!(cached_path(dir.path(), &id).is_none());
    }

    #[test]
    fn rejects_path_traversal_and_invalid_image_urls() {
        let dir = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        let outside_img = outside.path().join("secret.png");
        fs::write(&outside_img, b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x02\x00\x00\x00\x03").unwrap();
        assert!(queue_local_file(dir.path(), outside_img.to_str().unwrap()).is_none());
        assert!(queue_local_file(dir.path(), "file:///etc/passwd").is_none());
        assert!(queue_local_file(dir.path(), "../secret.png").is_none());
        assert!(register_local_image(dir.path(), &outside_img, None).unwrap().is_none());

        let details = format!(
            r#"{{"poster":"{}","backdrop":"file:///etc/passwd","still":"../secret.png","title":"x","posterObject":{{"objectId":"bad"}},"backdropObject":{{"objectId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}}}"#,
            outside_img.display()
        );
        let cleaned = clean_details(dir.path(), &details);
        assert!(!cleaned.contains("secret.png"));
        assert!(!cleaned.contains("file:"));
        assert!(!cleaned.contains("posterObject"));
        assert!(cleaned.contains("backdropObject"));
        assert!(portable_details(dir.path(), r#"{"poster":"https://image.example/a.jpg","title":"x"}"#, None)
            .contains("https://image.example"));
        assert!(is_remote_image_url("https://image.example/a.jpg"));
        assert!(!is_remote_image_url("javascript:alert(1)"));
        assert!(!is_remote_image_url("file:///etc/passwd"));
        assert!(cache_put(dir.path(), "bad", &[1], "image/jpeg", None).is_err());
        assert!(cached_path(dir.path(), "../x").is_none());
    }

    #[test]
    fn portable_details_replaces_local_paths_with_object_refs() {
        let dir = tempfile::tempdir().unwrap();
        let img = dir.path().join("b.jpg");
        fs::write(&img, b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x02\x00\x00\x00\x03").unwrap();
        let details = format!(
            "{{\"title\":\"x\",\"poster\":\"{}\",\"backdrop\":\"{}\",\"tmdbId\":1}}",
            img.display(),
            img.display()
        );
        let portable = portable_details(dir.path(), &details, None);
        assert!(!portable.contains(img.to_string_lossy().as_ref()));
        assert!(portable.contains("tmdbId"));
        assert!(portable.contains("posterObject") || queue_len(dir.path()) == 1);
        // 队列里已经登记，第二次导出不会重复。
        let _ = portable_details(dir.path(), &details, None);
        assert_eq!(queue_len(dir.path()), 1);
    }
}
