//! 观看进度文件的同步辅助。
//!
//! 本机源（本地 / strm / 网盘）的进度是 `dataDir` 下的 JSON 文件：
//! - `local-library-progress-<源id>.json`
//! - `cloud-progress-<源id>.json`
//!
//! 同步核心只认识统一分区，这里把每个文件里的每条观看记录包装成独立 item，
//! 这样两端分别观看同一个源里的不同影片不会整文件互相覆盖。应用时按文件名
//! 聚合后与本地已有条目合并，再原子写回。旧版按文件打包的 item 仍然兼容。
//!
//! 上限：最多 64 个文件、单文件 4 MiB；坏 JSON 不写回。

use std::fs;
use std::path::{Path, PathBuf};

use serde_json::{json, Value};

pub const MAX_FILES: usize = 64;
pub const MAX_FILE_BYTES: u64 = 4 * 1024 * 1024;

const PREFIXES: &[&str] = &["local-library-progress-", "cloud-progress-"];

fn eligible(name: &str) -> bool {
    name.ends_with(".json")
        && !name.ends_with(".tmp")
        && PREFIXES
            .iter()
            .any(|prefix| name.starts_with(prefix))
}

/// 扫描 `data_dir` 里的进度文件，导出成 `map` 分区。
pub fn export(data_dir: &Path) -> Value {
    let mut items = Vec::new();
    let Ok(entries) = fs::read_dir(data_dir) else {
        return json!({"kind": "map", "items": []});
    };
    let mut files: Vec<PathBuf> = entries
        .filter_map(|entry| entry.ok())
        .map(|entry| entry.path())
        .filter(|path| {
            path.file_name()
                .and_then(|name| name.to_str())
                .is_some_and(eligible)
        })
        .filter(|path| {
            fs::metadata(path)
                .map(|meta| meta.is_file() && meta.len() > 0 && meta.len() <= MAX_FILE_BYTES)
                .unwrap_or(false)
        })
        .collect();
    files.sort();
    for path in files.into_iter().take(MAX_FILES) {
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        let Ok(bytes) = fs::read(&path) else { continue };
        let Ok(value) = serde_json::from_slice::<Value>(&bytes) else {
            continue;
        };
        if let Some(map) = value.get("items").and_then(Value::as_object) {
            for (key, entry) in map {
                if key.is_empty() || key.len() > 1024 {
                    continue;
                }
                items.push(json!({
                    "id": format!("{name}::{key}"),
                    "data": {"name": name, "key": key, "entry": entry},
                }));
            }
        } else {
            // 兼容没有 items 映射的旧文件，保留文件级格式。
            items.push(json!({
                "id": name,
                "data": {"name": name, "json": value},
            }));
        }
    }
    json!({"kind": "map", "items": items})
}

/// 应用同步回来的分区；返回 (写入数, 跳过数)。
pub fn apply(data_dir: &Path, section: &Value) -> (usize, usize) {
    let Some(items) = section.get("items").and_then(Value::as_array) else {
        return (0, 0);
    };
    let mut applied = 0;
    let mut skipped = 0;
    let mut files: std::collections::BTreeMap<String, Vec<&Value>> = std::collections::BTreeMap::new();
    for item in items {
        let id_parts = item
            .get("id")
            .and_then(Value::as_str)
            .and_then(|id| id.split_once("::"));
        let Some(name) = item
            .get("data")
            .and_then(|data| data.get("name"))
            .and_then(Value::as_str)
            .or_else(|| id_parts.map(|(name, _)| name))
        else {
            skipped += 1;
            continue;
        };
        if !eligible(name) || name.contains(['/', '\\']) {
            skipped += 1;
            continue;
        }
        files.entry(name.to_owned()).or_default().push(item);
    }
    if files.len() > MAX_FILES {
        skipped += files.len() - MAX_FILES;
        files = files.into_iter().take(MAX_FILES).collect();
    }
    for (name, file_items) in files {
        let path = data_dir.join(&name);
        let mut document = fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
            .filter(Value::is_object)
            .unwrap_or_else(|| json!({"items": {}}));
        let mut changed = false;
        let mut file_skipped = 0usize;
        for item in file_items {
            if item.get("deleted").and_then(Value::as_bool).unwrap_or(false) {
                let key = item
                    .get("data")
                    .and_then(|data| data.get("key"))
                    .and_then(Value::as_str)
                    .or_else(|| {
                        item.get("id")
                            .and_then(Value::as_str)
                            .and_then(|id| id.split_once("::").map(|(_, key)| key))
                    });
                if let Some(key) = key {
                    if let Some(map) = document.get_mut("items").and_then(Value::as_object_mut) {
                        if map.remove(key).is_some() {
                            changed = true;
                        }
                    }
                }
                continue;
            }
            let Some(data) = item.get("data") else {
                file_skipped += 1;
                continue;
            };
            if let Some(key) = data.get("key").and_then(Value::as_str) {
                let Some(entry) = data.get("entry") else {
                    file_skipped += 1;
                    continue;
                };
                if key.is_empty() || key.len() > 1024 {
                    file_skipped += 1;
                    continue;
                }
                let Ok(object) = document.as_object_mut().ok_or(()) else {
                    file_skipped += 1;
                    continue;
                };
                let entries = object.entry("items").or_insert_with(|| json!({}));
                let Some(map) = entries.as_object_mut() else {
                    file_skipped += 1;
                    continue;
                };
                if map.get(key) != Some(entry) {
                    map.insert(key.to_owned(), entry.clone());
                    changed = true;
                }
            } else if let Some(value) = data.get("json") {
                if !value.is_object() {
                    file_skipped += 1;
                    continue;
                }
                if &document != value {
                    document = value.clone();
                    changed = true;
                }
            } else {
                file_skipped += 1;
            }
        }
        if !changed {
            skipped += file_skipped;
            continue;
        }
        let Ok(text) = serde_json::to_vec_pretty(&document) else {
            skipped += 1 + file_skipped;
            continue;
        };
        if text.len() as u64 > MAX_FILE_BYTES {
            skipped += 1 + file_skipped;
            continue;
        }
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, text).is_ok() && fs::rename(&tmp, &path).is_ok() {
            applied += 1;
        } else {
            skipped += 1;
        }
        skipped += file_skipped;
    }
    (applied, skipped)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exports_and_applies_progress_files() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(
            dir.path().join("local-library-progress-a.json"),
            br#"{"items":{"f/x":{"position":10,"duration":100}}}"#,
        )
        .unwrap();
        fs::write(dir.path().join("unrelated.json"), b"{}").unwrap();
        fs::write(dir.path().join("cloud-progress-q.json"), b"{bad").unwrap();

        let section = export(dir.path());
        let items = section["items"].as_array().unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0]["id"], "local-library-progress-a.json::f/x");
        assert_eq!(items[0]["data"]["key"], "f/x");

        let other = tempfile::tempdir().unwrap();
        fs::write(
            other.path().join("local-library-progress-a.json"),
            br#"{"items":{"local":{"position":5}}}"#,
        )
        .unwrap();
        let (applied, skipped) = apply(other.path(), &section);
        assert_eq!((applied, skipped), (1, 0));
        let text = fs::read_to_string(other.path().join("local-library-progress-a.json"))
            .unwrap();
        assert!(text.contains("\"position\": 10"));
        assert!(text.contains("\"local\""));
    }

    #[test]
    fn rejects_bad_names_and_non_objects() {
        let dir = tempfile::tempdir().unwrap();
        let section = json!({"kind":"map","items":[
            {"id":"../evil.json","data":{"name":"../evil.json","json":{"a":1}}},
            {"id":"local-library-progress-x.json","data":{"json":[1,2]}}
        ]});
        let (applied, skipped) = apply(dir.path(), &section);
        assert_eq!((applied, skipped), (0, 2));
    }

    #[test]
    fn deletes_entries_from_tombstone_without_data() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(
            dir.path().join("cloud-progress-a.json"),
            br#"{"items":{"movie-1":{"position":10},"movie-2":{"position":20}}}"#,
        )
        .unwrap();
        let section = json!({"kind":"map","items":[
            {"id":"cloud-progress-a.json::movie-1","deleted":true,"rev":{"t":2,"c":0,"d":"remote"}}
        ]});
        let (applied, skipped) = apply(dir.path(), &section);
        assert_eq!((applied, skipped), (1, 0));
        let text = fs::read_to_string(dir.path().join("cloud-progress-a.json")).unwrap();
        assert!(!text.contains("movie-1"));
        assert!(text.contains("movie-2"));
    }

    #[test]
    fn merges_entries_inside_same_file_independently() {
        let dir = tempfile::tempdir().unwrap();
        let other = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("cloud-progress-a.json"),
            br#"{"items":{"movie-1":{"position":10},"movie-2":{"position":20}}}"#).unwrap();
        let section = export(dir.path());
        let mut remote = section.clone();
        remote["items"].as_array_mut().unwrap().retain(|item| item["data"]["key"] == "movie-2");
        remote["items"].as_array_mut().unwrap()[0]["data"]["entry"]["position"] = json!(25);
        fs::write(other.path().join("cloud-progress-a.json"),
            br#"{"items":{"movie-1":{"position":10}}}"#).unwrap();
        let (applied, skipped) = apply(other.path(), &remote);
        assert_eq!((applied, skipped), (1, 0));
        let text = fs::read_to_string(other.path().join("cloud-progress-a.json")).unwrap();
        assert!(text.contains("\"movie-1\""));
        assert!(text.contains("\"movie-2\""));
        assert!(text.contains("\"position\": 25"));
    }
}
