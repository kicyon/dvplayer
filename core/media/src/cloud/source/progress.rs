//! 网盘源的本地观看进度。
//!
//! 进度只写本机，不回写网盘。文件名按源 id 分开，避免两个网盘源的
//! `f/…` id 互相覆盖；结构与本地源的 `ProgressEntry` 保持同一套字段名，
//! 以后要合并时不用迁移。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

#[derive(Default, Serialize, Deserialize)]
struct ProgressFile {
    #[serde(default)]
    items: BTreeMap<String, ProgressEntry>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ProgressEntry {
    pub position: u64,
    pub duration: u64,
    /// unix 秒。
    pub at: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub series: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub season: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub episode: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub poster: Option<String>,
}

pub struct ProgressStore {
    file: Option<PathBuf>,
    gate: Mutex<()>,
}

impl ProgressStore {
    pub fn new(data_dir: &str, source_id: &str) -> Self {
        let dir = data_dir.trim();
        let file = (!dir.is_empty()).then(|| {
            Path::new(dir).join(format!(
                "cloud-progress-{}.json",
                safe_file_stem(source_id)
            ))
        });
        Self {
            file,
            gate: Mutex::new(()),
        }
    }

    fn load(&self) -> ProgressFile {
        let Some(path) = &self.file else {
            return ProgressFile::default();
        };
        fs::read(path)
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default()
    }

    fn save(&self, progress: &ProgressFile) {
        let Some(path) = &self.file else {
            return;
        };
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let Ok(text) = serde_json::to_vec_pretty(progress) else {
            return;
        };
        let tmp = path.with_extension("json.tmp");
        if fs::write(&tmp, text).is_ok() {
            let _ = fs::rename(&tmp, path);
        }
    }

    pub fn get(&self, item_id: &str) -> ProgressEntry {
        self.load().items.get(item_id).cloned().unwrap_or_default()
    }

    pub fn put(&self, item_id: &str, position: u64, duration: u64, title: Option<String>) {
        let _guard = self
            .gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut progress = self.load();
        let entry = progress.items.entry(item_id.to_owned()).or_default();
        entry.position = position;
        entry.duration = duration.max(entry.duration);
        entry.at = crate::cloud::now_secs();
        if let Some(title) = title {
            entry.title = Some(title);
        }
        self.save(&progress);
    }

    pub fn remove(&self, item_id: &str) {
        let _guard = self
            .gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut progress = self.load();
        if progress.items.remove(item_id).is_some() {
            self.save(&progress);
        }
    }

    pub fn entries(&self) -> Vec<(String, ProgressEntry)> {
        self.load().items.into_iter().collect()
    }
}

fn safe_file_stem(value: &str) -> String {
    let mut out: String = value
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.' {
                c
            } else {
                '_'
            }
        })
        .collect();
    if out.is_empty() {
        out.push_str("cloud");
    }
    out
}
