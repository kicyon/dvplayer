//! 本机同步状态、加密备份与原子写。
//!
//! 状态文件 `<dataDir>/sync/state.json` 只存非秘密元数据：设备 id、远端地址、
//! epoch/ETag、分区哈希与时钟、待应用包的指针。**不存口令、WebDAV 密码或
//! 任何配置内容**；`last.dvpkg` / `pending.dvpkg` 是用同步密钥加密的包。
//!
//! 落盘失败或文件损坏不能让同步永久不可用：`state.json` 解析失败会改名备份
//! 后重建，备份索引损坏会从每份备份的 meta 文件重建。
//!
//! 并发契约：**同一 dataDir 只允许一个进程打开**（FFI/平台侧必须保证的单实例
//! 要求，进程内 `SYNC_BUSY` 闩挡不住跨进程）。磁盘层靠 [`write_atomic`] 的
//! 唯一临时名 + 原子 rename 保证并发写也不会产生混字节损坏（退化为
//! last-writer-wins），但跨进程的状态互相覆盖无法在磁盘层阻止。

use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use serde::{Deserialize, Serialize};

use super::crypto::KdfParams;
use super::merge::Rev;
use super::package::{Writer, HARD_MAX_PACKAGE_BYTES};
use super::{ErrorCode, SyncError};

pub const STATE_SCHEMA: u32 = 1;
pub const STATE_FILE: &str = "state.json";
pub const LAST_PACKAGE_FILE: &str = "last.dvpkg";
pub const PENDING_PACKAGE_FILE: &str = "pending.dvpkg";
pub const BACKUP_DIR: &str = "backups";
pub const BACKUP_KEEP: usize = 10;
pub const REMOTE_BLOB_KEEP: usize = 5;
pub const MAX_STATE_BYTES: usize = 1024 * 1024;
pub const MAX_BACKUP_BYTES: usize = 8 * 1024 * 1024 + 4096;

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct RemoteConfig {
    pub base_url: String,
    pub username: String,
    /// 用户显式允许 HTTP（凭据会明文过网）。
    pub allow_http: bool,
    /// 仅在桌面端有意义；Android 的 rustls 不读系统钥匙串。
    pub allow_self_signed: bool,
}

impl RemoteConfig {
    pub fn is_configured(&self) -> bool {
        !self.base_url.trim().is_empty()
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct ItemState {
    pub hash: String,
    pub rev: Rev,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct SectionState {
    pub hash: String,
    pub rev: Rev,
    pub items: BTreeMap<String, ItemState>,
    pub tombstones: Vec<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct PendingSync {
    pub package_id: String,
    pub epoch: u64,
    pub etag: String,
    pub manifest_sha256: String,
    pub remote_epoch: u64,
    pub at_ms: i64,
    /// 待应用包的元数据；`commit` 时整体写进 `sections`。
    pub sections: BTreeMap<String, SectionState>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct SyncState {
    pub schema: u32,
    pub device_id: String,
    pub remote: RemoteConfig,
    pub last_epoch: u64,
    pub last_etag: String,
    pub last_manifest_sha256: String,
    pub last_sync_at_ms: i64,
    pub last_result: String,
    /// `strong` / `weak` / `none` / `verify`
    pub etag_mode: String,
    pub pending: Option<PendingSync>,
    pub sections: BTreeMap<String, SectionState>,
}

impl SyncState {
    pub fn configured(&self) -> bool {
        self.remote.is_configured()
    }

    pub fn etag_mode_or(&self, fallback: &str) -> String {
        if self.etag_mode.is_empty() {
            fallback.to_owned()
        } else {
            self.etag_mode.clone()
        }
    }
}

pub struct StateStore {
    dir: PathBuf,
    pub data: SyncState,
}

impl StateStore {
    /// 打开 `<data_dir>/sync`，必要时创建目录并生成设备 id。
    pub fn open(data_dir: &Path) -> Result<Self, SyncError> {
        if data_dir.as_os_str().is_empty() {
            return Err(SyncError::not_configured("数据目录为空"));
        }
        let dir = data_dir.join("sync");
        fs::create_dir_all(&dir).map_err(|_| SyncError::internal("无法创建同步目录"))?;
        let path = dir.join(STATE_FILE);
        let mut data = match fs::read(&path) {
            Ok(bytes) => match serde_json::from_slice::<SyncState>(&bytes) {
                Ok(data) if !bytes.is_empty() => data,
                _ => {
                    // 损坏（断电写一半 / 手改错）：改名留证后重建。
                    let backup = dir.join(format!(
                        "{STATE_FILE}.corrupt-{}",
                        std::time::SystemTime::now()
                            .duration_since(std::time::UNIX_EPOCH)
                            .map(|value| value.as_secs())
                            .unwrap_or(0)
                    ));
                    let _ = fs::rename(&path, &backup);
                    SyncState::default()
                }
            },
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => SyncState::default(),
            Err(_) => return Err(SyncError::internal("无法读取同步状态")),
        };
        if data.schema == 0 {
            data.schema = STATE_SCHEMA;
        }
        if data.schema > STATE_SCHEMA {
            return Err(SyncError::new(
                ErrorCode::UnsupportedVersion,
                "同步状态来自更新版本的应用",
            ));
        }
        if data.device_id.is_empty() {
            data.device_id = new_device_id();
        }
        let store = Self { dir, data };
        store.persist()?;
        Ok(store)
    }

    /// 短事务辅助：克隆状态做修改，`replace` 再整体落盘。
    pub fn clone_data(&self) -> SyncState {
        self.data.clone()
    }

    pub fn replace(&mut self, data: SyncState) -> Result<(), SyncError> {
        self.data = data;
        self.persist()
    }

    pub fn sync_dir(&self) -> &Path {
        &self.dir
    }

    pub fn data(&self) -> &SyncState {
        &self.data
    }

    pub fn data_mut(&mut self) -> &mut SyncState {
        &mut self.data
    }

    pub fn persist(&self) -> Result<(), SyncError> {
        let mut data = self.data.clone();
        data.schema = STATE_SCHEMA;
        let bytes = serde_json::to_vec(&data).map_err(|_| SyncError::internal("状态序列化失败"))?;
        if bytes.len() > MAX_STATE_BYTES {
            return Err(SyncError::internal("同步状态过大"));
        }
        write_atomic(&self.dir.join(STATE_FILE), &bytes)
    }

    pub fn last_package_path(&self) -> PathBuf {
        self.dir.join(LAST_PACKAGE_FILE)
    }

    pub fn pending_package_path(&self) -> PathBuf {
        self.dir.join(PENDING_PACKAGE_FILE)
    }

    pub fn backups_dir(&self) -> PathBuf {
        self.dir.join(BACKUP_DIR)
    }

    /// 把已提交的包留作 extras 缓存，同时清掉待应用文件。
    pub fn commit_pending(&mut self, package_id: &str) -> Result<(), SyncError> {
        let pending = self
            .data
            .pending
            .take()
            .ok_or_else(|| SyncError::new(ErrorCode::Conflict, "没有待应用的同步包"))?;
        if pending.package_id != package_id {
            self.data.pending = Some(pending);
            return Err(SyncError::new(ErrorCode::Conflict, "待应用包已变化，请重新同步"));
        }
        let pending_path = self.pending_package_path();
        let last_path = self.last_package_path();
        if pending_path.exists() {
            // 走原子写整体替换：last.dvpkg 不会经历「先消失再出现」的中间态。
            // 旧实现先 remove 旧包再 rename，两步之间崩溃会丢基线；
            // write_atomic 的唯一临时名 + rename 同时避免并发写互相穿插。
            let bytes = read_limited(&pending_path, HARD_MAX_PACKAGE_BYTES + 4096)?;
            write_atomic(&last_path, &bytes)?;
            remove_if_exists(&pending_path)?;
        }
        self.data.sections = pending.sections;
        self.data.last_epoch = pending.epoch;
        self.data.last_etag = pending.etag;
        self.data.last_manifest_sha256 = pending.manifest_sha256;
        self.data.last_sync_at_ms = pending.at_ms;
        self.persist()
    }

    /// 清空本机同步状态（远端不动）。保留设备 id 与远端配置。
    pub fn reset(&mut self, drop_backups: bool) -> Result<(), SyncError> {
        self.data.last_epoch = 0;
        self.data.last_etag.clear();
        self.data.last_manifest_sha256.clear();
        self.data.last_sync_at_ms = 0;
        self.data.last_result = "reset".to_owned();
        self.data.etag_mode.clear();
        self.data.pending = None;
        self.data.sections.clear();
        for path in [self.pending_package_path(), self.last_package_path()] {
            remove_if_exists(&path)?;
        }
        if drop_backups {
            let dir = self.backups_dir();
            if dir.exists() {
                fs::remove_dir_all(&dir).map_err(|_| SyncError::internal("无法清理同步备份"))?;
            }
        }
        self.persist()
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Default, PartialEq, Eq)]
#[serde(rename_all = "camelCase", default)]
pub struct BackupMeta {
    pub id: String,
    pub at_ms: i64,
    pub epoch: u64,
    pub size: u64,
    pub writer_id: String,
    pub kdf: KdfParams,
    pub check: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct BackupIndex {
    entries: Vec<BackupMeta>,
}

/// 写入一份加密备份（二进制信封），并修剪到 10 份。
pub fn save_backup(
    store: &StateStore,
    writer: &Writer,
    kdf: &KdfParams,
    check: &[u8],
    envelope: &[u8],
) -> Result<String, SyncError> {
    let dir = store.backups_dir();
    fs::create_dir_all(&dir).map_err(|_| SyncError::internal("无法创建备份目录"))?;
    let at_ms = now_ms();
    let epoch = super::package::decode_envelope(envelope)?.epoch;
    let id = format!("b{at_ms}-{epoch}-{}", store.data.device_id);
    let file = dir.join(format!("{id}.dvpkg"));
    write_atomic(&file, envelope)?;
    let meta = BackupMeta {
        id: id.clone(),
        at_ms,
        epoch,
        size: envelope.len() as u64,
        writer_id: writer.id.clone(),
        kdf: kdf.clone(),
        check: B64.encode(check),
    };
    let meta_bytes =
        serde_json::to_vec(&meta).map_err(|_| SyncError::internal("备份元数据序列化失败"))?;
    write_atomic(&dir.join(format!("{id}.meta.json")), &meta_bytes)?;
    let index = scan_backups(&dir);
    write_index(&dir, &index)?;
    prune_backups_dir(&dir, &index, BACKUP_KEEP)?;
    Ok(id)
}

pub fn list_backups(store: &StateStore) -> Vec<BackupMeta> {
    let dir = store.backups_dir();
    if !dir.exists() {
        return Vec::new();
    }
    let index = read_index(&dir).unwrap_or_else(|| scan_backups(&dir));
    index.entries
}

pub fn read_backup(store: &StateStore, id: &str) -> Result<(BackupMeta, Vec<u8>), SyncError> {
    if !valid_backup_id(id) {
        return Err(SyncError::new(ErrorCode::Conflict, "备份不存在"));
    }
    let dir = store.backups_dir();
    let meta_bytes = fs::read(dir.join(format!("{id}.meta.json")))
        .map_err(|_| SyncError::new(ErrorCode::Conflict, "备份不存在"))?;
    let meta: BackupMeta = serde_json::from_slice(&meta_bytes)
        .map_err(|_| SyncError::new(ErrorCode::Conflict, "备份索引损坏"))?;
    if meta.id != id {
        return Err(SyncError::new(ErrorCode::Conflict, "备份索引损坏"));
    }
    let bytes = read_limited(&dir.join(format!("{id}.dvpkg")), MAX_BACKUP_BYTES)?;
    Ok((meta, bytes))
}

fn valid_backup_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 96
        && id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

fn scan_backups(dir: &Path) -> BackupIndex {
    let mut entries = Vec::new();
    if let Ok(read_dir) = fs::read_dir(dir) {
        for entry in read_dir.flatten() {
            let name = entry.file_name();
            let Some(name) = name.to_str() else { continue };
            let Some(_id) = name.strip_suffix(".meta.json") else { continue };
            let Ok(bytes) = fs::read(entry.path()) else { continue };
            if let Ok(meta) = serde_json::from_slice::<BackupMeta>(&bytes) {
                entries.push(meta);
            }
        }
    }
    entries.sort_by(|left, right| right.at_ms.cmp(&left.at_ms).then(right.id.cmp(&left.id)));
    BackupIndex { entries }
}

fn read_index(dir: &Path) -> Option<BackupIndex> {
    let bytes = fs::read(dir.join("index.json")).ok()?;
    let index: BackupIndex = serde_json::from_slice(&bytes).ok()?;
    if index.entries.len() > 64 {
        return None;
    }
    Some(index)
}

fn write_index(dir: &Path, index: &BackupIndex) -> Result<(), SyncError> {
    let mut sorted = index.clone();
    sorted
        .entries
        .sort_by(|left, right| right.at_ms.cmp(&left.at_ms).then(right.id.cmp(&left.id)));
    sorted.entries.truncate(BACKUP_KEEP);
    let bytes =
        serde_json::to_vec(&sorted).map_err(|_| SyncError::internal("备份索引序列化失败"))?;
    write_atomic(&dir.join("index.json"), &bytes)
}

fn prune_backups_dir(dir: &Path, index: &BackupIndex, keep: usize) -> Result<(), SyncError> {
    let mut entries = index.entries.clone();
    entries.sort_by(|left, right| right.at_ms.cmp(&left.at_ms).then(right.id.cmp(&left.id)));
    for meta in entries.into_iter().skip(keep) {
        if !valid_backup_id(&meta.id) {
            continue;
        }
        remove_if_exists(&dir.join(format!("{}.dvpkg", meta.id)))?;
        remove_if_exists(&dir.join(format!("{}.meta.json", meta.id)))?;
    }
    Ok(())
}

pub fn read_limited(path: &Path, limit: usize) -> Result<Vec<u8>, SyncError> {
    let metadata = fs::metadata(path).map_err(|_| SyncError::internal("无法读取同步文件"))?;
    if metadata.len() > limit as u64 {
        return Err(SyncError::too_large("同步文件超过大小上限"));
    }
    fs::read(path).map_err(|_| SyncError::internal("无法读取同步文件"))
}

pub fn read_optional_limited(path: &Path, limit: usize) -> Result<Option<Vec<u8>>, SyncError> {
    match fs::metadata(path) {
        Ok(metadata) => {
            if metadata.len() > limit as u64 {
                return Err(SyncError::too_large("同步文件超过大小上限"));
            }
            Ok(Some(fs::read(path).map_err(|_| SyncError::internal("无法读取同步文件"))?))
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(_) => Err(SyncError::internal("无法读取同步文件")),
    }
}

pub fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), SyncError> {
    let parent = path.parent().ok_or_else(|| SyncError::internal("路径无效"))?;
    fs::create_dir_all(parent).map_err(|_| SyncError::internal("无法创建目录"))?;
    let name = path
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(|| SyncError::internal("路径无效"))?;
    let (temp, mut file) =
        open_unique_temp(parent, name).ok_or_else(|| SyncError::internal("无法写入文件"))?;
    file.write_all(bytes)
        .map_err(|_| SyncError::internal("无法写入文件"))?;
    file.sync_all().ok();
    drop(file);
    set_private_permissions(&temp);
    if fs::rename(&temp, path).is_err() {
        // Windows 上 rename 不覆盖已有文件。
        let _ = fs::remove_file(path);
        fs::rename(&temp, path).map_err(|_| SyncError::internal("无法保存文件"))?;
    }
    set_private_permissions(path);
    Ok(())
}

static TEMP_SEQ: AtomicU32 = AtomicU32::new(0);

/// 以 O_EXCL（create_new）打开唯一命名的临时文件，返回 `(路径, 句柄)`。
///
/// 临时名包含 pid、纳秒时间戳与进程内序号。同一 dataDir 被两个进程（或两个
/// 线程）并发写同一目标时，各自持有独立临时文件，不会截断/覆盖对方写到一半
/// 的内容；rename 是原子替换，目标文件只会是「某一次完整写入」。并发碰撞
/// 退化为 last-writer-wins，不再产生混字节损坏。名字碰撞（概率可忽略）时
/// 重试，仍失败返回 None 由调用方报错。
fn open_unique_temp(parent: &Path, name: &str) -> Option<(PathBuf, fs::File)> {
    for _ in 0..8 {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|value| value.as_nanos())
            .unwrap_or(0);
        let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let temp = parent.join(format!(".{name}.{}-{nanos:x}-{seq:x}.tmp", std::process::id()));
        match fs::OpenOptions::new().write(true).create_new(true).open(&temp) {
            Ok(file) => return Some((temp, file)),
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return None,
        }
    }
    None
}

pub fn remove_if_exists(path: &Path) -> Result<(), SyncError> {
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(_) => Err(SyncError::internal("无法删除文件")),
    }
}

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|value| value.as_millis() as i64)
        .unwrap_or(0)
}

pub fn new_device_id() -> String {
    let mut bytes = [0u8; 4];
    if getrandom::fill(&mut bytes).is_err() {
        let stamp = now_ms() as u64;
        return format!("{:08x}", stamp as u32);
    }
    let mut out = String::with_capacity(8);
    for byte in bytes {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

#[cfg(unix)]
fn set_private_permissions(path: &Path) {
    use std::os::unix::fs::PermissionsExt;
    let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
}

#[cfg(not(unix))]
fn set_private_permissions(_path: &Path) {}

#[cfg(test)]
mod tests {
    use super::*;

    fn store() -> (tempfile::TempDir, StateStore) {
        let dir = tempfile::tempdir().unwrap();
        let store = StateStore::open(dir.path()).unwrap();
        (dir, store)
    }

    #[test]
    fn state_roundtrip_and_device_id() {
        let (dir, mut store) = store();
        assert_eq!(store.data.device_id.len(), 8);
        store.data.last_epoch = 9;
        store.data.remote.base_url = "https://dav.example.com/dav".into();
        store.persist().unwrap();

        let reopened = StateStore::open(dir.path()).unwrap();
        assert_eq!(reopened.data.last_epoch, 9);
        assert_eq!(reopened.data.remote.base_url, "https://dav.example.com/dav");
        assert_eq!(reopened.data.device_id, store.data.device_id);
    }

    #[test]
    fn corrupt_state_is_backed_up_and_rebuilt() {
        let (dir, store) = store();
        let path = dir.path().join("sync").join(STATE_FILE);
        fs::write(&path, b"{not json").unwrap();
        let reopened = StateStore::open(dir.path()).unwrap();
        assert!(reopened.data.last_epoch == 0);
        let backups = fs::read_dir(dir.path().join("sync"))
            .unwrap()
            .flatten()
            .filter(|entry| {
                entry
                    .file_name()
                    .to_string_lossy()
                    .starts_with("state.json.corrupt-")
            })
            .count();
        assert_eq!(backups, 1);
        // 重建后马上可用。
        assert!(path.exists());
        drop(store);
    }

    #[test]
    fn backups_keep_latest_ten_and_list_newest_first() {
        let (_dir, store) = store();
        let writer = Writer::default();
        let kdf = KdfParams::new([1u8; 16]);
        for epoch in 1..=12u64 {
            let nonce = [0u8; 24];
            let envelope = super::super::package::encode_envelope(epoch, &nonce, b"ciphertext-0123456789");
            save_backup(&store, &writer, &kdf, &[7u8; 16], &envelope).unwrap();
        }
        let list = list_backups(&store);
        assert_eq!(list.len(), BACKUP_KEEP);
        assert!(list[0].at_ms >= list[1].at_ms);
        assert_eq!(list[0].epoch, 12);
    }

    #[test]
    fn corrupt_backup_index_is_rebuilt_from_meta() {
        let (_dir, store) = store();
        let writer = Writer::default();
        let kdf = KdfParams::new([1u8; 16]);
        let envelope = super::super::package::encode_envelope(3, &[0u8; 24], b"ciphertext-0123456789");
        let id = save_backup(&store, &writer, &kdf, &[7u8; 16], &envelope).unwrap();
        fs::write(store.backups_dir().join("index.json"), b"broken").unwrap();
        let list = list_backups(&store);
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].id, id);
    }

    #[test]
    fn reset_clears_state_but_keeps_identity() {
        let (_dir, mut store) = store();
        let device = store.data.device_id.clone();
        store.data.last_epoch = 5;
        store.data.sections.insert(
            "sources".into(),
            SectionState { hash: "abc".into(), ..SectionState::default() },
        );
        store.reset(false).unwrap();
        assert_eq!(store.data.last_epoch, 0);
        assert!(store.data.sections.is_empty());
        assert_eq!(store.data.device_id, device);
    }

    #[test]
    fn backup_id_rejects_path_traversal() {
        let (_dir, store) = store();
        assert!(read_backup(&store, "../../etc/passwd").is_err());
    }

    #[test]
    fn concurrent_write_atomic_never_interleaves() {
        // 同一目标被多线程（模拟同 dataDir 双进程）并发写：临时名唯一 +
        // rename 原子替换，最终文件必须是某一次完整写入，绝不混字节。
        // 旧实现固定临时名 `.name.tmp`，两个写者共享同一临时文件，会互相
        // 截断/穿插半截内容并把混字节结果 rename 上盘。
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("state.json");
        let payload_a = "A".repeat(8192);
        let payload_b = "B".repeat(8192);
        std::thread::scope(|scope| {
            for _ in 0..4 {
                for payload in [payload_a.clone(), payload_b.clone()] {
                    let path = path.clone();
                    scope.spawn(move || {
                        for _ in 0..32 {
                            write_atomic(&path, payload.as_bytes()).unwrap();
                        }
                    });
                }
            }
        });
        let final_bytes = fs::read(&path).unwrap();
        assert!(
            final_bytes == payload_a.as_bytes() || final_bytes == payload_b.as_bytes(),
            "并发写产生了混字节内容（长度 {}）",
            final_bytes.len()
        );
    }

    #[test]
    fn write_atomic_leaves_no_fixed_name_temp() {
        // 唯一临时名钉住：写入后目录里不得再出现旧的固定名 `.name.tmp`，
        // 否则双进程并发仍会在该固定名上互相覆盖。
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("state.json");
        write_atomic(&path, b"payload").unwrap();
        let leftovers = fs::read_dir(dir.path())
            .unwrap()
            .flatten()
            .filter(|entry| entry.file_name() == ".state.json.tmp")
            .count();
        assert_eq!(leftovers, 0);
        assert_eq!(fs::read(&path).unwrap(), b"payload");
    }
}
