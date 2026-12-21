//! TMDB 响应的持久缓存：跨任务、跨媒体库复用同一份作品资料和图片。
//!
//! 位置：`<dataDir>/scrape-cache/tmdb/`，一个键一个 JSON 文件，写入先 `.tmp` 再 rename。
//! 键里带作品类型、ID、语言（以及季集和图片规格），换语言或规格自然读到不同条目；
//! 有效期内直接命中，过期后仍能读出来给离线展示用（[`TmdbCache::stale`]），
//! 显式刷新（强制刮削、手动刷新）会绕过有效期重新请求并覆盖旧条目。

use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::scrape::cache::CACHE_DIR;

/// `scrape-cache` 下的子目录。
pub const TMDB_DIR: &str = "tmdb";
/// 作品详情（含背景图路径）的有效期。
pub const DETAIL_TTL: i64 = 24 * 60 * 60;
/// 搜索候选的有效期；结果会变，别留太久。
pub const SEARCH_TTL: i64 = 60 * 60;
/// 已下载图片映射的有效期；图片文件本身按内容哈希长期复用。
pub const IMAGE_TTL: i64 = 30 * 24 * 60 * 60;

/// 任务级内存索引的条目上限；超过后按插入顺序淘汰旧的未落盘项。
const MEMORY_ENTRIES: usize = 2048;
/// 任务级内存索引的近似字节上限，避免大搜索结果长期占用内存。
const MEMORY_BYTES: usize = 16 * 1024 * 1024;
const FLUSH_BATCH: usize = 64;

#[derive(Clone, Serialize, Deserialize)]
struct Entry {
    at: i64,
    data: Value,
}

struct MemEntry {
    at: i64,
    data: Value,
    bytes: usize,
}

#[derive(Default)]
struct CacheState {
    memory: HashMap<String, MemEntry>,
    order: VecDeque<String>,
    pending: HashSet<String>,
    memory_bytes: usize,
}

impl CacheState {
    fn value_bytes(value: &Value) -> usize {
        serde_json::to_vec(value).map(|bytes| bytes.len()).unwrap_or(0)
    }

    fn remember(&mut self, key: &str, entry: Entry) {
        let bytes = Self::value_bytes(&entry.data);
        if let Some(old) = self.memory.get(key) {
            self.memory_bytes = self.memory_bytes.saturating_sub(old.bytes);
        } else {
            self.order.push_back(key.to_owned());
        }
        self.memory_bytes = self.memory_bytes.saturating_add(bytes);
        self.memory.insert(
            key.to_owned(),
            MemEntry {
                at: entry.at,
                data: entry.data,
                bytes,
            },
        );
        self.evict();
    }

    fn evict(&mut self) {
        let mut attempts = self.order.len();
        while (self.memory.len() > MEMORY_ENTRIES || self.memory_bytes > MEMORY_BYTES)
            && attempts > 0
        {
            attempts -= 1;
            let Some(oldest) = self.order.pop_front() else {
                break;
            };
            if self.pending.contains(&oldest) {
                self.order.push_back(oldest);
                continue;
            }
            if let Some(removed) = self.memory.remove(&oldest) {
                self.memory_bytes = self.memory_bytes.saturating_sub(removed.bytes);
            }
        }
    }
}

struct Flight {
    done: Mutex<Option<Result<Value, String>>>,
    wake: Condvar,
}

/// leader 路径的清理 guard：正常结束前发布结果；若 load() panic，
/// Drop 仍会移除在途记录并以错误唤醒等待者，同键可重试，不会永久挂起。
struct FlightGuard<'a> {
    flights: &'a Mutex<HashMap<String, Arc<Flight>>>,
    key: String,
    flight: Arc<Flight>,
}

impl FlightGuard<'_> {
    /// 发布加载结果并唤醒等待者。
    fn publish(&self, outcome: Result<Value, String>) {
        let mut done = self
            .flight
            .done
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *done = Some(outcome);
        self.flight.wake.notify_all();
    }
}

impl Drop for FlightGuard<'_> {
    fn drop(&mut self) {
        self.flights
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .remove(&self.key);
        let mut done = self
            .flight
            .done
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if done.is_none() {
            // load() panic 未发布结果：以错误唤醒等待者，避免同键后续请求挂起。
            *done = Some(Err("并发加载异常退出，请重试".to_string()));
            self.flight.wake.notify_all();
        }
    }
}

static TMP_ID: AtomicU64 = AtomicU64::new(0);

/// 一次图片查找的身份：作品、可选的季集、规格。
#[derive(Clone, Copy)]
pub struct Art<'a> {
    pub kind: &'a str,
    pub id: i64,
    pub season: Option<i32>,
    pub episode: Option<i32>,
    pub size: &'a str,
}

pub struct TmdbCache {
    dir: PathBuf,
    state: Mutex<CacheState>,
    flights: Mutex<HashMap<String, Arc<Flight>>>,
}

impl TmdbCache {
    pub fn open(data_dir: &Path) -> Self {
        Self {
            dir: data_dir.join(CACHE_DIR).join(TMDB_DIR),
            state: Mutex::new(CacheState::default()),
            flights: Mutex::new(HashMap::new()),
        }
    }

    /// 有效期内命中；过期条目仍留在磁盘上，交给 [`Self::stale`]。
    pub fn get(&self, key: &str, ttl: i64) -> Option<Value> {
        let entry = self.entry(key)?;
        let age = now().saturating_sub(entry.at);
        // 时钟回拨时 age 为负，按“刚写入”处理。
        (age <= ttl).then_some(entry.data)
    }

    /// 不看有效期，只要写过就读出来；用于离线或请求失败时兜底。
    pub fn stale(&self, key: &str) -> Option<Value> {
        self.entry(key).map(|entry| entry.data)
    }

    fn entry(&self, key: &str) -> Option<Entry> {
        if let Some(entry) = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .memory
            .get(key)
            .map(|entry| Entry {
                at: entry.at,
                data: entry.data.clone(),
            })
        {
            return Some(entry);
        }
        let entry = self.read(key)?;
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .remember(key, entry.clone());
        Some(entry)
    }

    pub fn put(&self, key: &str, data: &Value) {
        let entry = Entry {
            at: now(),
            data: data.clone(),
        };
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.remember(key, entry);
        state.pending.insert(key.to_owned());
        if state.pending.len() >= FLUSH_BATCH {
            self.flush_locked(&mut state);
        }
    }

    /// 把本任务积累的待写条目原子落盘；阶段结束或任务结束调用。
    pub fn flush(&self) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        self.flush_locked(&mut state);
    }

    fn flush_locked(&self, state: &mut CacheState) {
        if state.pending.is_empty() {
            return;
        }
        let keys: Vec<String> = state.pending.iter().cloned().collect();
        for key in keys {
            let Some(entry) = state.memory.get(&key).map(|entry| Entry {
                at: entry.at,
                data: entry.data.clone(),
            }) else {
                state.pending.remove(&key);
                continue;
            };
            if self.write_entry(&key, &entry) {
                state.pending.remove(&key);
            }
        }
    }

    fn write_entry(&self, key: &str, entry: &Entry) -> bool {
        let path = self.path(key);
        let Some(parent) = path.parent() else {
            return false;
        };
        if fs::create_dir_all(parent).is_err() {
            return false;
        }
        let Ok(bytes) = serde_json::to_vec(entry) else {
            return false;
        };
        let tmp = path.with_extension(format!(
            "{}.{}.tmp",
            std::process::id(),
            TMP_ID.fetch_add(1, Ordering::Relaxed)
        ));
        if fs::write(&tmp, &bytes).is_ok() && fs::rename(&tmp, &path).is_ok() {
            true
        } else {
            let _ = fs::remove_file(&tmp);
            false
        }
    }

    /// 同一缓存键同时只允许一个请求在途；其它等待者复用它的结果。
    pub(crate) fn single_flight(
        &self,
        key: &str,
        load: impl FnOnce() -> Result<Value, String>,
    ) -> Result<(Value, bool), String> {
        let leader = {
            let mut flights = self
                .flights
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(flight) = flights.get(key) {
                Err(flight.clone())
            } else {
                let flight = Arc::new(Flight {
                    done: Mutex::new(None),
                    wake: Condvar::new(),
                });
                flights.insert(key.to_owned(), flight.clone());
                Ok(flight)
            }
        };
        let flight = match leader {
            Ok(flight) => flight,
            // 已有同键请求在途：锁外等待其结果。
            Err(flight) => {
                let mut done = flight
                    .done
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                loop {
                    if let Some(result) = done.as_ref() {
                        return result.clone().map(|value| (value, true));
                    }
                    done = flight
                        .wake
                        .wait(done)
                        .unwrap_or_else(|poisoned| poisoned.into_inner());
                }
            }
        };
        let guard = FlightGuard {
            flights: &self.flights,
            key: key.to_owned(),
            flight: flight.clone(),
        };
        let outcome = load();
        guard.publish(outcome.clone());
        outcome.map(|value| (value, false))
    }

    /// 删掉某个前缀下的条目（显式刷新、换匹配后清理旧作品）。
    pub fn invalidate(&self, prefix: &str) -> usize {
        let memory_keys: Vec<String> = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .memory
            .keys()
            .filter(|key| key.starts_with(prefix))
            .cloned()
            .collect();
        // 未落盘的内存条目不会出现在目录遍历里，需要单独计数。
        let memory_only = memory_keys
            .iter()
            .filter(|key| !self.path(key).is_file())
            .count();
        let mut removed = 0;
        self.walk(&self.dir, prefix, &mut removed);
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        for key in memory_keys {
            if let Some(entry) = state.memory.remove(&key) {
                state.memory_bytes = state.memory_bytes.saturating_sub(entry.bytes);
            }
            state.pending.remove(&key);
        }
        removed + memory_only
    }

    fn walk(&self, dir: &Path, prefix: &str, removed: &mut usize) {
        let Ok(entries) = fs::read_dir(dir) else {
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                self.walk(&path, prefix, removed);
                continue;
            }
            let Some(key) = self.key_of(&path) else {
                continue;
            };
            if key.starts_with(prefix) && fs::remove_file(&path).is_ok() {
                *removed += 1;
            }
        }
    }

    fn key_of(&self, path: &Path) -> Option<String> {
        let rel = path.strip_prefix(&self.dir).ok()?.to_str()?;
        Some(rel.replace('\\', "/"))
    }

    fn read(&self, key: &str) -> Option<Entry> {
        let bytes = fs::read(self.path(key)).ok()?;
        serde_json::from_slice(&bytes).ok()
    }

    fn path(&self, key: &str) -> PathBuf {
        let mut path = self.dir.clone();
        let mut parts = key.split('/').peekable();
        while let Some(part) = parts.next() {
            if parts.peek().is_none() {
                path.push(format!("{part}.json"));
            } else {
                path.push(part);
            }
        }
        path
    }
}

/// 只保留文件系统安全的字符，避免语言、规格之类的输入带出目录。
fn clean(part: &str) -> String {
    part.chars()
        .take(32)
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_') {
                c
            } else {
                '_'
            }
        })
        .collect()
}

fn fnv(value: &str) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in value.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x100_0000_01b3);
    }
    hash
}

pub fn details_key(kind: &str, id: i64, language: &str) -> String {
    format!("details/{}/{id}/{}", clean(kind), clean(language))
}

pub fn posters_key(kind: &str, id: i64) -> String {
    format!("posters/{}/{id}", clean(kind))
}

pub fn search_key(kind: &str, query: &str, year: Option<i32>, language: &str) -> String {
    let year = year.map(|y| y.to_string()).unwrap_or_default();
    format!(
        "search/{}/{:016x}/{}/{year}",
        clean(kind),
        fnv(query),
        clean(language)
    )
}

pub fn still_key(id: i64, season: i32, episode: i32, language: &str) -> String {
    format!("still/{id}/{season}/{episode}/{}", clean(language))
}

/// 图片映射按作品、季集和规格分开，换规格会重新下载而不是复用错尺寸的图。
pub fn image_key(art: &Art<'_>, path: &str) -> String {
    let slot = match (art.season, art.episode) {
        (Some(season), Some(episode)) => format!("s{season}e{episode}"),
        _ => "main".to_owned(),
    };
    format!(
        "image/{}/{}/{}/{:016x}",
        clean(art.kind),
        art.id,
        format_args!("{}{}", slot, clean(art.size)),
        fnv(path)
    )
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

impl Drop for TmdbCache {
    fn drop(&mut self) {
        self.flush();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "dvplayer-tmdb-{tag}-{}-{}",
            std::process::id(),
            now()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn reuses_entries_within_ttl_and_keeps_them_stale_after() {
        let dir = temp_dir("ttl");
        let cache = TmdbCache::open(&dir);
        let key = details_key("movie", 438631, "zh-CN");
        cache.put(&key, &json!({"id": 438631}));
        cache.flush();
        assert_eq!(cache.get(&key, DETAIL_TTL).unwrap()["id"], 438631);
        assert!(cache.get(&key, -1).is_none());
        assert_eq!(cache.stale(&key).unwrap()["id"], 438631);

        let mut entry: Entry = serde_json::from_slice(&fs::read(cache.path(&key)).unwrap()).unwrap();
        entry.at -= DETAIL_TTL + 1;
        fs::write(cache.path(&key), serde_json::to_vec(&entry).unwrap()).unwrap();
        let cache = TmdbCache::open(&dir);
        assert!(cache.get(&key, DETAIL_TTL).is_none());
        assert_eq!(cache.stale(&key).unwrap()["id"], 438631);
    }
    #[test]
    fn shares_entries_across_instances() {
        let dir = temp_dir("shared");
        let key = details_key("movie", 603, "zh-CN");
        let cache = TmdbCache::open(&dir);
        cache.put(&key, &json!({"id": 603}));
        cache.flush();
        let other = TmdbCache::open(&dir);
        assert_eq!(other.get(&key, DETAIL_TTL).unwrap()["id"], 603);
        assert_eq!(other.invalidate("details/movie/603"), 1);
        assert!(other.get(&key, DETAIL_TTL).is_none());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn scopes_keys_by_work_language_and_size() {
        let dir = temp_dir("keys");
        let cache = TmdbCache::open(&dir);
        cache.put(&details_key("tv", 1399, "zh-CN"), &json!({"a": 1}));
        assert!(cache.get(&details_key("tv", 1399, "en-US"), DETAIL_TTL).is_none());
        assert!(cache.get(&details_key("movie", 1399, "zh-CN"), DETAIL_TTL).is_none());

        let poster = Art {
            kind: "tv",
            id: 1399,
            season: None,
            episode: None,
            size: "w780",
        };
        cache.put(&image_key(&poster, "/a.jpg"), &json!({"path": "/x.jpg"}));
        let small = Art { size: "w342", ..poster };
        assert!(cache.get(&image_key(&small, "/a.jpg"), IMAGE_TTL).is_none());
        assert!(cache.get(&image_key(&poster, "/b.jpg"), IMAGE_TTL).is_none());
        assert!(cache.get(&image_key(&poster, "/a.jpg"), IMAGE_TTL).is_some());
        assert!(cache.stale(&still_key(1399, 1, 2, "zh-CN")).is_none());
    }

    #[test]
    fn invalidates_by_prefix() {
        let dir = temp_dir("invalidate");
        let cache = TmdbCache::open(&dir);
        cache.put(&details_key("tv", 1399, "zh-CN"), &json!({"id": 1399}));
        cache.put(&details_key("tv", 1399, "en-US"), &json!({"id": 1399}));
        cache.put(&posters_key("tv", 1399), &json!({"id": 1399}));
        cache.put(&details_key("tv", 1400, "zh-CN"), &json!({"id": 1400}));
        let removed = cache.invalidate("details/tv/1399/");
        assert_eq!(removed, 2);
        assert!(cache.stale(&details_key("tv", 1399, "zh-CN")).is_none());
        assert!(cache.stale(&posters_key("tv", 1399)).is_some());
        assert!(cache.stale(&details_key("tv", 1400, "zh-CN")).is_some());
        assert_eq!(cache.invalidate("posters/tv/1399"), 1);
        assert!(cache.stale(&posters_key("tv", 1399)).is_none());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ignores_damaged_entries() {
        let dir = temp_dir("damaged");
        let cache = TmdbCache::open(&dir);
        let key = search_key("movie", "沙丘", Some(2021), "zh-CN");
        let path = cache.path(&key);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(&path, b"{not json").unwrap();
        assert!(cache.stale(&key).is_none());
        cache.put(&key, &json!({"items": []}));
        cache.flush();
        assert!(cache.stale(&key).is_some());
        assert!(TmdbCache::open(&dir).stale(&key).is_some());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn coalesces_inflight_loads_for_one_key() {
        let dir = temp_dir("flight");
        let cache = std::sync::Arc::new(TmdbCache::open(&dir));
        let key = details_key("movie", 1, "zh-CN");
        let loads = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let barrier = Arc::new(std::sync::Barrier::new(4));
        let mut handles = Vec::new();
        for _ in 0..4 {
            let cache = cache.clone();
            let key = key.clone();
            let loads = loads.clone();
            let barrier = barrier.clone();
            handles.push(std::thread::spawn(move || {
                barrier.wait();
                cache
                    .single_flight(&key, || {
                        loads.fetch_add(1, Ordering::SeqCst);
                        std::thread::sleep(std::time::Duration::from_millis(30));
                        Ok(json!({"id": 1}))
                    })
                    .unwrap()
            }));
        }
        let mut joined = 0;
        for handle in handles {
            let (value, coalesced) = handle.join().unwrap();
            assert_eq!(value["id"], 1);
            joined += usize::from(coalesced);
        }
        assert_eq!(loads.load(Ordering::SeqCst), 1);
        assert_eq!(joined, 3);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn leader_panic_cleans_up_and_allows_retry() {
        let dir = temp_dir("panic");
        let cache = std::sync::Arc::new(TmdbCache::open(&dir));
        let key = details_key("movie", 9, "zh-CN");
        // load() panic 由 catch_unwind 捕获，guard 应在展开期间清理在途记录。
        let caught = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            cache.single_flight(&key, || panic!("模拟加载异常"))
        }));
        assert!(caught.is_err());
        // 同键可正常重试，并成为新的 leader。
        let (value, coalesced) = cache
            .single_flight(&key, || Ok(json!({"id": 9})))
            .unwrap();
        assert_eq!(value["id"], 9);
        assert!(!coalesced);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn follower_is_woken_when_leader_panics() {
        let dir = temp_dir("panic-follower");
        let cache = std::sync::Arc::new(TmdbCache::open(&dir));
        let key = details_key("movie", 10, "zh-CN");
        let entered = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let release = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let entered_leader = entered.clone();
        let release_leader = release.clone();
        let cache_leader = cache.clone();
        let key_leader = key.clone();
        let leader = std::thread::spawn(move || {
            std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                cache_leader.single_flight(&key_leader, || {
                    entered_leader.store(true, Ordering::SeqCst);
                    // 等 follower 进入等待后再 panic，确保 follower 确实在等这个键。
                    while !release_leader.load(Ordering::SeqCst) {
                        std::thread::sleep(std::time::Duration::from_millis(1));
                    }
                    panic!("模拟加载异常")
                })
            }))
        });
        // 等 leader 进入 load：此时该键的在途记录必然已存在。
        let mut waited = 0;
        while !entered.load(Ordering::SeqCst) {
            std::thread::sleep(std::time::Duration::from_millis(1));
            waited += 1;
            assert!(waited < 5_000, "leader 未进入 load");
        }
        // follower 等待同键：leader panic 时应收到错误而不是永久挂起。
        let (tx, rx) = std::sync::mpsc::channel();
        let cache_follower = cache.clone();
        let key_follower = key.clone();
        std::thread::spawn(move || {
            let outcome = cache_follower.single_flight(&key_follower, || Ok(json!({"id": 10})));
            let _ = tx.send(outcome);
        });
        // follower 的在途查找是微秒级操作；稍作等待确保其已进入等待，再触发 panic。
        std::thread::sleep(std::time::Duration::from_millis(300));
        release.store(true, Ordering::SeqCst);
        let outcome = rx
            .recv_timeout(std::time::Duration::from_secs(10))
            .expect("follower 挂起：guard 未唤醒等待者");
        assert!(outcome.is_err());
        // leader 线程确实以 panic 收场（被 catch_unwind 捕获）。
        assert!(leader.join().unwrap().is_err());
        // panic 之后同键可正常重试。
        let (value, coalesced) = cache
            .single_flight(&key, || Ok(json!({"id": 10})))
            .unwrap();
        assert_eq!(value["id"], 10);
        assert!(!coalesced);
        let _ = fs::remove_dir_all(&dir);
    }
}
