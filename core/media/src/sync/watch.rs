//! G2 统一观看记录：按可靠内容身份合并，记录完成与重置事件。
//!
//! 旧来源进度文件仍由 `progress` 模块处理；这里是新的按内容记录模型，
//! 本机没有旧文件时不自动伪造数据。每条记录带 HLC，合并按事件版本取新，
//! 不按“进度更远”覆盖，重看或重置不会被旧进度顶掉。

use super::merge::{self, Rev, Section};
use super::{SyncError, ErrorCode, state};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

static WATCH_LOCK: Mutex<()> = Mutex::new(());

fn lock_watch() -> MutexGuard<'static, ()> {
    WATCH_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

#[derive(Clone, Debug, Serialize, Deserialize, Default, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct WatchRecord {
    pub content_key: String,
    pub variant_key: String,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub finished: bool,
    pub reset: bool,
    pub event_at_ms: i64,
    pub hlc: Rev,
    pub device_id: String,
    pub origin_source_uid: String,
    pub origin_item_id: String,
    pub title: String,
    pub series_title: String,
    pub season: u32,
    pub episode: u32,
}

impl WatchRecord {
    pub fn id(&self) -> String {
        format!("{}|{}", self.content_key, self.variant_key)
    }

    /// 同一作品不同剪辑版本按时长分桶，避免 2 小时版和 3 小时导演版共用续播点。
    pub fn compatible(&self, duration_ms: u64) -> bool {
        if self.duration_ms == 0 || duration_ms == 0 {
            return true;
        }
        let diff = self.duration_ms.abs_diff(duration_ms);
        let tolerance = (self.duration_ms.max(duration_ms) / 20).max(60_000);
        diff <= tolerance
    }
}

/// 时长换算为版本桶键；0 表示未知时长，交给调用方沿用已有记录。
pub fn variant_for_duration(duration_ms: u64) -> String {
    if duration_ms == 0 {
        String::new()
    } else {
        format!("dur:{}", duration_ms / 300_000)
    }
}

impl WatchRecord {
    fn normalize(mut self) -> Result<Self, SyncError> {
        self.content_key = self.content_key.trim().to_owned();
        self.variant_key = self.variant_key.trim().to_owned();
        if self.content_key.is_empty() || self.content_key.len() > 256 {
            return Err(SyncError::invalid_argument("观看记录缺少有效内容身份"));
        }
        if self.variant_key.len() > 128 {
            return Err(SyncError::invalid_argument("观看记录版本标识过长"));
        }
        if self.reset {
            self.position_ms = 0;
            self.finished = false;
        }
        Ok(self)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct WatchUpdate {
    pub content_key: String,
    pub variant_key: String,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub finished: bool,
    pub reset: bool,
    pub origin_source_uid: String,
    pub origin_item_id: String,
    pub title: String,
    pub series_title: String,
    pub season: u32,
    pub episode: u32,
}

fn store_path(data_dir: &Path) -> PathBuf {
    data_dir.join("sync").join("watch-records.json")
}

fn legacy_marker_path(data_dir: &Path) -> PathBuf {
    data_dir.join("sync").join("watch-legacy-migrated.json")
}

/// 本机稳定的观看记录设备 ID；跨端 HLC 并列时靠它决出确定性顺序。
pub fn device_id(data_dir: &Path) -> String {
    let path = data_dir.join("sync").join("watch-device-id");
    if let Ok(text) = fs::read_to_string(&path) {
        let trimmed = text.trim();
        if !trimmed.is_empty() && trimmed.len() <= 128 {
            return trimmed.to_owned();
        }
    }
    let id = state::new_device_id();
    let _ = fs::create_dir_all(data_dir.join("sync"));
    let _ = state::write_atomic(&path, id.as_bytes());
    id
}

fn load_map(data_dir: &Path) -> Result<BTreeMap<String, WatchRecord>, SyncError> {
    let path = store_path(data_dir);
    let bytes = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(BTreeMap::new()),
        Err(_) => return Err(SyncError::internal("无法读取观看记录")),
    };
    if bytes.is_empty() {
        return Ok(BTreeMap::new());
    }
    let records: Vec<WatchRecord> = serde_json::from_slice(&bytes)
        .map_err(|_| SyncError::internal("观看记录文件损坏，未自动覆盖"))?;
    let mut map = BTreeMap::new();
    for record in records {
        let record = record.normalize()?;
        map.insert(record.id(), record);
    }
    Ok(map)
}

fn save_map(data_dir: &Path, map: &BTreeMap<String, WatchRecord>) -> Result<(), SyncError> {
    let dir = data_dir.join("sync");
    fs::create_dir_all(&dir).map_err(|_| SyncError::internal("无法创建观看记录目录"))?;
    let records: Vec<&WatchRecord> = map.values().collect();
    let bytes = serde_json::to_vec(&records).map_err(|_| SyncError::internal("观看记录序列化失败"))?;
    state::write_atomic(&store_path(data_dir), &bytes)
}

/// 合并两条同 ID 记录：显式事件按 HLC 新者胜，不用位置大小判断。
pub fn merge_record(left: &WatchRecord, right: &WatchRecord) -> WatchRecord {
    if right.hlc > left.hlc {
        right.clone()
    } else {
        left.clone()
    }
}

/// 记录一次播放事件，写入本地并返回更新后的记录。
pub fn update(
    data_dir: &Path,
    device_id: &str,
    input: WatchUpdate,
    now_ms: i64,
) -> Result<Vec<WatchRecord>, SyncError> {
    let _guard = lock_watch();
    let mut map = load_map(data_dir)?;
    let mut record = WatchRecord {
        content_key: input.content_key,
        variant_key: input.variant_key,
        position_ms: input.position_ms,
        duration_ms: input.duration_ms,
        finished: input.finished,
        reset: input.reset,
        event_at_ms: now_ms,
        hlc: Rev::default(),
        device_id: device_id.to_owned(),
        origin_source_uid: input.origin_source_uid,
        origin_item_id: input.origin_item_id,
        title: input.title,
        series_title: input.series_title,
        season: input.season,
        episode: input.episode,
    };
    // 时长未知（例如详情页标记已看/重置）时沿用该作品最近一条记录的版本桶，
    // 否则会凭空多出一个 "play" 记录，和播放中写入的 "dur:*" 记录并存。
    if record.variant_key.is_empty() {
        let inherited = map
            .values()
            .filter(|existing| existing.content_key == record.content_key)
            .max_by(|a, b| a.hlc.cmp(&b.hlc))
            .map(|existing| existing.variant_key.clone())
            .unwrap_or_default();
        record.variant_key = if inherited.is_empty() {
            if input.duration_ms > 0 {
                variant_for_duration(input.duration_ms)
            } else {
                "play".to_owned()
            }
        } else {
            inherited
        };
    }
    record = record.normalize()?;
    let id = record.id();
    let previous = map.get(&id);
    let base_hlc = previous.map(|r| r.hlc.clone()).unwrap_or_default();
    record.hlc = merge::next_rev(&base_hlc, now_ms, device_id);
    map.insert(id, record.clone());
    save_map(data_dir, &map)?;
    Ok(vec![record])
}

/// 同一内容身份的最新记录（用于跨源续播）；兼容时长版本才采用。
pub fn resume_position(
    data_dir: &Path,
    content_key: &str,
    duration_ms: u64,
) -> Result<Option<WatchRecord>, SyncError> {
    let _guard = lock_watch();
    let map = load_map(data_dir)?;
    let found = map
        .values()
        .filter(|record| record.content_key == content_key && record.compatible(duration_ms))
        .max_by(|a, b| a.hlc.cmp(&b.hlc))
        .cloned();
    Ok(found)
}

pub fn list(data_dir: &Path) -> Result<Vec<WatchRecord>, SyncError> {
    let _guard = lock_watch();
    ensure_legacy_migrated_locked(data_dir, state::now_ms())?;
    Ok(load_map(data_dir)?.into_values().collect())
}

/// 旧版 `local-library-progress-*.json` / `cloud-progress-*.json` 一次性转换。
/// 转换后旧文件继续保留（旧客户端仍可能读取），新事件由 Hub 写入 WatchRecord。
pub fn ensure_legacy_migrated(data_dir: &Path, now_ms: i64) -> Result<usize, SyncError> {
    let _guard = lock_watch();
    ensure_legacy_migrated_locked(data_dir, now_ms)
}

fn ensure_legacy_migrated_locked(data_dir: &Path, now_ms: i64) -> Result<usize, SyncError> {
    if legacy_marker_path(data_dir).is_file() {
        return Ok(0);
    }
    let entries = match fs::read_dir(data_dir) {
        Ok(entries) => entries,
        Err(_) => return Ok(0),
    };
    let candidates: Vec<PathBuf> = entries
        .filter_map(|entry| entry.ok())
        .map(|entry| entry.path())
        .filter(|path| {
            path.file_name()
                .and_then(|name| name.to_str())
                .is_some_and(|name| {
                    name.ends_with(".json")
                        && (name.starts_with("local-library-progress-")
                            || name.starts_with("cloud-progress-"))
                })
        })
        .collect();
    if candidates.is_empty() {
        return Ok(0);
    }
    let mut files = Vec::new();
    let mut complete = candidates.len() <= 64;
    for path in candidates {
        match fs::metadata(&path) {
            Ok(meta) if meta.is_file() && meta.len() > 0 && meta.len() <= 4 * 1024 * 1024 => {
                files.push(path);
            }
            _ => complete = false,
        }
    }
    files.sort();
    let mut map = load_map(data_dir)?;
    let mut imported = 0usize;
    for path in files {
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
            complete = false;
            continue;
        };
        let source = name
            .strip_prefix("local-library-progress-")
            .or_else(|| name.strip_prefix("cloud-progress-"))
            .and_then(|rest| rest.strip_suffix(".json"))
            .unwrap_or("");
        let Ok(bytes) = fs::read(&path) else {
            complete = false;
            continue;
        };
        let Ok(value) = serde_json::from_slice::<Value>(&bytes) else {
            complete = false;
            continue;
        };
        let Some(items) = value.get("items").and_then(Value::as_object) else {
            complete = false;
            continue;
        };
        for (key, entry) in items {
            if key.is_empty() || key.len() > 1024 {
                complete = false;
                continue;
            }
            let Some(entry) = entry.as_object() else {
                complete = false;
                continue;
            };
            let position = entry.get("position").and_then(Value::as_u64).unwrap_or(0);
            let duration = entry.get("duration").and_then(Value::as_u64).unwrap_or(0);
            let at = entry.get("at").and_then(Value::as_i64).unwrap_or(0);
            let event_at_ms = if at > 0 { at.saturating_mul(1000) } else { now_ms };
            let finished = duration > 0 && position.saturating_mul(100) >= duration.saturating_mul(95);
            let variant = {
                let derived = variant_for_duration(duration.saturating_mul(1000));
                if derived.is_empty() { "play".to_owned() } else { derived }
            };
            let record = WatchRecord {
                content_key: format!("src:{source}:{key}"),
                variant_key: variant,
                position_ms: position.saturating_mul(1000),
                duration_ms: duration.saturating_mul(1000),
                finished,
                reset: false,
                event_at_ms,
                hlc: Rev::new(event_at_ms, 0, "legacy"),
                device_id: "legacy".to_owned(),
                origin_source_uid: source.to_owned(),
                origin_item_id: key.clone(),
                title: entry.get("title").and_then(Value::as_str).unwrap_or("").to_owned(),
                series_title: entry.get("series").and_then(Value::as_str).unwrap_or("").to_owned(),
                season: entry.get("season").and_then(Value::as_i64).unwrap_or(0).max(0) as u32,
                episode: entry.get("episode").and_then(Value::as_i64).unwrap_or(0).max(0) as u32,
            };
            let Ok(record) = record.normalize() else {
                complete = false;
                continue;
            };
            let id = record.id();
            let replace = map.get(&id).is_none_or(|existing| record.hlc > existing.hlc);
            if replace {
                map.insert(id, record);
                imported += 1;
            }
        }
    }
    if imported > 0 {
        save_map(data_dir, &map)?;
    }
    // 只有全部候选文件都成功读完并覆盖时才写一次性标记；否则留待下次重试，
    // 避免临时读取失败 / 超大文件 / 长 key 被永久跳过。
    if complete {
        let marker = serde_json::to_vec(&json!({"version": 1}))
            .map_err(|_| SyncError::internal("迁移标记序列化失败"))?;
        let dir = data_dir.join("sync");
        fs::create_dir_all(&dir).map_err(|_| SyncError::internal("无法创建迁移目录"))?;
        state::write_atomic(&legacy_marker_path(data_dir), &marker)?;
    }
    Ok(imported)
}

/// 选区导出为 v2 的 `watch` 分区（kind=map，按 `content_key|variant_key` 做条目）。
pub fn export_section(data_dir: &Path) -> Result<Value, SyncError> {
    let _guard = lock_watch();
    let _ = ensure_legacy_migrated_locked(data_dir, state::now_ms());
    let map = load_map(data_dir)?;
    let mut items = map
        .into_values()
        .map(|record| {
            json!({
                "kind": "map",
                "rev": record.hlc,
                "items": [{
                    "id": record.id(),
                    "data": record,
                    "rev": record.hlc,
                }]
            })
        })
        .collect::<Vec<_>>();
    // 上方保持结构简单的同时合并成单个 map 分区。
    let mut section = Section {
        kind: "map".to_owned(),
        rev: Rev::default(),
        data: None,
        items: BTreeMap::new(),
        extra: Map::new(),
    };
    for value in items.drain(..) {
        let merged = Section::from_json(&value);
        for (id, item) in merged.items {
            if section.items.get(&id).is_none_or(|known| item.rev > known.rev) {
                if item.rev > section.rev {
                    section.rev = item.rev.clone();
                }
                section.items.insert(id, item);
            }
        }
    }
    Ok(section.to_json())
}

/// 合并远端 `watch` 分区，返回实际发生变化的条目数。
pub fn merge_section(data_dir: &Path, section_value: &Value) -> Result<usize, SyncError> {
    let _guard = lock_watch();
    let section = Section::from_json(section_value);
    let mut map = load_map(data_dir)?;
    let mut changed = 0usize;
    for (id, item) in section.items {
        if item.deleted {
            if map.remove(&id).is_some() {
                changed += 1;
            }
            continue;
        }
        let Some(data) = item.data else { continue; };
        let mut record: WatchRecord = serde_json::from_value(data)
            .map_err(|_| SyncError::invalid_argument("远端观看记录格式错误"))?;
        record = record.normalize()?;
        if record.id() != id {
            return Err(SyncError::invalid_argument("远端观看记录 ID 不一致"));
        }
        let replace = match map.get(&id) {
            Some(existing) => merge_record(existing, &record) != *existing,
            None => true,
        };
        if replace {
            map.insert(id, record);
            changed += 1;
        }
    }
    if changed > 0 {
        save_map(data_dir, &map)?;
    }
    Ok(changed)
}

/// 整剧/整季“标记已看/未看”时同步清理对应单集观看记录。
pub fn mark_watched_prefixes(
    data_dir: &Path,
    device_id: &str,
    prefixes: &[String],
    watched: bool,
    now_ms: i64,
) -> Result<usize, SyncError> {
    if prefixes.is_empty() {
        return Ok(0);
    }
    let _guard = lock_watch();
    let mut map = load_map(data_dir)?;
    let mut changed = 0usize;
    for record in map.values_mut() {
        let matches = prefixes.iter().any(|prefix| {
            if prefix.ends_with(':') {
                record.content_key.starts_with(prefix)
            } else {
                record.content_key == *prefix
            }
        });
        if !matches {
            continue;
        }
        if watched {
            if record.finished && record.position_ms == 0 && !record.reset {
                continue;
            }
            record.finished = true;
            record.reset = false;
            record.position_ms = 0;
        } else {
            if record.reset && record.position_ms == 0 {
                continue;
            }
            record.reset = true;
            record.finished = false;
            record.position_ms = 0;
        }
        record.event_at_ms = now_ms;
        record.hlc = merge::next_rev(&record.hlc, now_ms, device_id);
        record.device_id = device_id.to_owned();
        changed += 1;
    }
    if changed > 0 {
        save_map(data_dir, &map)?;
    }
    Ok(changed)
}

pub fn ensure_valid_key(key: &str) -> Result<(), SyncError> {
    if key.trim().is_empty() {
        return Err(SyncError::new(ErrorCode::InvalidArgument, "缺少内容身份"));
    }
    Ok(())
}

pub(super) fn call(op: &str, payload: &Value) -> Result<Value, SyncError> {
    let dir = super::resolve_data_dir(payload)?;
    match op {
        "list" => {
            let records = list(&dir)?;
            Ok(serde_json::to_value(records).map_err(|_| SyncError::internal("观看记录序列化失败"))?)
        }
        "export" => export_section(&dir),
        "merge" => {
            let section = payload.get("section").ok_or_else(|| SyncError::invalid_argument("缺少 section"))?;
            Ok(json!({"changed": merge_section(&dir, section)?}))
        }
        "update" => {
            let device_id = payload.get("deviceId").and_then(Value::as_str).unwrap_or("");
            if device_id.trim().is_empty() {
                return Err(SyncError::invalid_argument("缺少 deviceId"));
            }
            let input: WatchUpdate = payload.get("record")
                .cloned()
                .map(serde_json::from_value)
                .transpose()
                .map_err(|_| SyncError::invalid_argument("观看记录参数无效"))?
                .ok_or_else(|| SyncError::invalid_argument("缺少 record"))?;
            let now = payload.get("nowMs").and_then(Value::as_i64).unwrap_or_else(state::now_ms);
            let records = update(&dir, device_id, input, now)?;
            Ok(serde_json::to_value(records).map_err(|_| SyncError::internal("观看记录序列化失败"))?)
        }
        _ => Err(SyncError::invalid_argument("不支持的观看记录操作")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn update_at(pos: u64, now: i64, finished: bool, reset: bool) -> WatchUpdate {
        WatchUpdate {
            content_key: "tmdb:movie:438631".into(),
            variant_key: "cut:162m".into(),
            position_ms: pos,
            duration_ms: 9_720_000,
            finished,
            reset,
            origin_source_uid: "source-a".into(),
            origin_item_id: "item-1".into(),
            title: "Dune".into(),
            ..Default::default()
        }
    }

    #[test]
    fn concurrent_updates_are_serialized() {
        let dir = tempfile::tempdir().unwrap();
        std::thread::scope(|scope| {
            for thread in 0..4 {
                let path = dir.path();
                scope.spawn(move || {
                    for index in 0..8 {
                        let key = format!("tmdb:movie:{}", thread);
                        let input = WatchUpdate {
                            content_key: key,
                            position_ms: (index * 1_000) as u64,
                            duration_ms: 100_000,
                            origin_source_uid: "src".into(),
                            origin_item_id: format!("m{thread}"),
                            title: format!("M{thread}"),
                            ..Default::default()
                        };
                        update(path, &format!("dev-{thread}"), input, 10_000 + thread).unwrap();
                    }
                });
            }
        });
        let records = list(dir.path()).unwrap();
        assert_eq!(records.len(), 4);
        assert!(records.iter().all(|record| record.position_ms == 7_000));
    }

    #[test]
    fn mark_watched_prefixes_clears_matching_records_only() {
        let dir = tempfile::tempdir().unwrap();
        let ep = |key: &str, item: &str| WatchUpdate {
            content_key: key.into(),
            position_ms: 40_000,
            duration_ms: 100_000,
            origin_source_uid: "src".into(),
            origin_item_id: item.into(),
            title: item.into(),
            ..Default::default()
        };
        update(dir.path(), "dev", ep("tmdb:tv:1:s1:e2", "e2"), 10_000).unwrap();
        update(dir.path(), "dev", ep("tmdb:tv:1:s2:e1", "e1"), 10_000).unwrap();
        assert_eq!(
            mark_watched_prefixes(dir.path(), "dev", &["tmdb:tv:1:s1:".into()], true, 20_000).unwrap(),
            1
        );
        let records = list(dir.path()).unwrap();
        let s1 = records.iter().find(|r| r.content_key == "tmdb:tv:1:s1:e2").unwrap();
        assert!(s1.finished);
        assert_eq!(s1.position_ms, 0);
        let s2 = records.iter().find(|r| r.content_key == "tmdb:tv:1:s2:e1").unwrap();
        assert!(!s2.finished);
        assert_eq!(s2.position_ms, 40_000);
        assert!(resume_position(dir.path(), "tmdb:tv:1:s1:e2", 100_000).unwrap().unwrap().finished);
        assert_eq!(
            mark_watched_prefixes(dir.path(), "dev", &["tmdb:tv:1:s1:".into()], false, 30_000).unwrap(),
            1
        );
        let reset = list(dir.path()).unwrap()
            .into_iter().find(|r| r.content_key == "tmdb:tv:1:s1:e2").unwrap();
        assert!(reset.reset && !reset.finished && reset.position_ms == 0);
    }

    #[test]
    fn inherits_variant_and_migrates_legacy_progress_once() {
        let dir = tempfile::tempdir().unwrap();
        let first = WatchUpdate {
            content_key: "tmdb:movie:603".into(),
            position_ms: 10_000,
            duration_ms: 9_720_000,
            origin_source_uid: "src-a".into(),
            origin_item_id: "c:10".into(),
            ..Default::default()
        };
        let written = update(dir.path(), "dev-a", first, 10_000).unwrap();
        assert_eq!(written[0].variant_key, variant_for_duration(9_720_000));
        // 标记已看/重置没有时长：沿用同一作品的版本桶，不新建 play 记录。
        let finished = WatchUpdate {
            content_key: "tmdb:movie:603".into(),
            finished: true,
            origin_source_uid: "src-a".into(),
            origin_item_id: "c:10".into(),
            ..Default::default()
        };
        let updated = update(dir.path(), "dev-a", finished, 20_000).unwrap();
        assert_eq!(updated[0].variant_key, written[0].variant_key);
        assert!(updated[0].finished);
        assert!(resume_position(dir.path(), "tmdb:movie:603", 9_720_000).unwrap().is_some());
        // 时长差过大的剪辑版本不共用续播点。
        let first2 = WatchUpdate {
            content_key: "tmdb:movie:604".into(),
            position_ms: 10_000,
            duration_ms: 7_200_000,
            origin_source_uid: "src-a".into(),
            origin_item_id: "c:11".into(),
            ..Default::default()
        };
        update(dir.path(), "dev-a", first2, 30_000).unwrap();
        assert!(resume_position(dir.path(), "tmdb:movie:604", 12_000_000).unwrap().is_none());
        assert!(resume_position(dir.path(), "tmdb:movie:604", 7_260_000).unwrap().is_some());

        std::fs::write(
            dir.path().join("local-library-progress-src-a.json"),
            r#"{"items":{"c:10":{"position":50,"duration":100,"at":1000,"title":"Dune"}}}"#,
        )
        .unwrap();
        let imported = ensure_legacy_migrated(dir.path(), 50_000).unwrap();
        assert_eq!(imported, 1);
        let records = list(dir.path()).unwrap();
        let migrated = records
            .iter()
            .find(|record| record.content_key == "src:src-a:c:10")
            .unwrap();
        assert_eq!(migrated.position_ms, 50_000);
        assert_eq!(migrated.duration_ms, 100_000);
        assert_eq!(migrated.origin_source_uid, "src-a");
        assert_eq!(migrated.title, "Dune");
        assert_eq!(ensure_legacy_migrated(dir.path(), 50_000).unwrap(), 0);
    }

    #[test]
    fn latest_hlc_wins_and_reset_is_explicit() {
        let dir = tempfile::tempdir().unwrap();
        let a = update(dir.path(), "dev-a", update_at(1000, 10_000, false, false), 10_000).unwrap();
        let hint = a[0].hlc.clone();
        let remote = json!({
            "kind": "map",
            "items": [{
                "id": "tmdb:movie:438631|cut:162m",
                "data": {
                    "contentKey": "tmdb:movie:438631",
                    "variantKey": "cut:162m",
                    "positionMs": 2000,
                    "durationMs": 9720000,
                    "finished": false,
                    "reset": false,
                    "eventAtMs": 20_000,
                    "hlc": {"t": 20_000, "c": 0, "d": "dev-b"},
                    "deviceId": "dev-b"
                }
            }]
        });
        assert_eq!(merge_section(dir.path(), &remote).unwrap(), 1);
        let records = list(dir.path()).unwrap();
        assert_eq!(records[0].position_ms, 2000);
        assert_eq!(records[0].device_id, "dev-b");
        assert!(records[0].hlc > hint);
        // 较旧的重置事件不应覆盖较新的播放事件。
        let old_reset = json!({
            "kind": "map",
            "items": [{
                "id": "tmdb:movie:438631|cut:162m",
                "data": {
                    "contentKey": "tmdb:movie:438631",
                    "variantKey": "cut:162m",
                    "hlc": {"t": 15_000, "c": 0, "d": "dev-c"},
                    "reset": true
                }
            }]
        });
        assert_eq!(merge_section(dir.path(), &old_reset).unwrap(), 0);
        assert_eq!(list(dir.path()).unwrap()[0].position_ms, 2000);
        let reset = update(dir.path(), "dev-a", update_at(9000, 30_000, false, true), 30_000).unwrap();
        assert!(reset[0].reset);
        assert_eq!(reset[0].position_ms, 0);
        let exported = export_section(dir.path()).unwrap();
        assert_eq!(exported["items"].as_array().unwrap().len(), 1);
    }
}
