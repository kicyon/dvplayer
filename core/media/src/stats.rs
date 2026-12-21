//! 源的库统计（电影 / 剧集数量）与按源的磁盘缓存。
//!
//! 服务器卡片上的「电影:N 剧集:N」由这里统一算：
//! - Emby / Jellyfin 走 `/Items/Counts`（一次请求拿到两个数）；
//! - Plex 按 `/library/sections` 的类型汇总每个库的 `totalSize`；
//! - 飞牛按 `/item/list` 的 `tags.type` 分别取 Movie / TV 的 total；
//! - 本地目录等拿不到统计的源返回错误，界面整行不显示（不放 0 占位）。
//!
//! 缓存按源一个文件，放在调用方给的目录下：先读缓存立即显示，再在后台刷新。
//! 文件损坏时当作没有缓存（顺手改名留档），下次成功刷新会重建；不会出现
//! 「坏一次就永久不可用」。

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::error::{MediaError, Result};
use crate::sources::{create, MediaSource, SourceConfig};

/// 缓存放在调用方目录下的这个子目录里，三端用同一套布局。
pub const CACHE_SUBDIR: &str = "dv-source-stats";

/// 一次统计请求的预算。卡片是后台加载，不能像普通列表那样等 30 秒。
pub const FETCH_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(8);

/// 一个源的电影 / 剧集数量。拿不到的字段为 `None`，界面不显示占位。
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceCounts {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub movies: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series: Option<u64>,
}

impl SourceCounts {
    pub fn new(movies: Option<u64>, series: Option<u64>) -> Self {
        Self { movies, series }
    }

    /// 两个数都没有等于没拿到，界面不该画空行。
    pub fn is_empty(&self) -> bool {
        self.movies.is_none() && self.series.is_none()
    }
}

/// 缓存文件的内容：记录源类型，改了类型的源不能继续用旧数字。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CachedCounts {
    kind: String,
    #[serde(flatten)]
    counts: SourceCounts,
    updated_at_ms: u64,
}

/// 支持统计的源类型。本地目录 / SMB 等返回错误，不参与缓存。
fn supported(kind: &str) -> bool {
    matches!(normalize_kind(kind).as_str(), "fnos" | "emby" | "jellyfin" | "plex")
}

fn normalize_kind(kind: &str) -> String {
    let kind = kind.trim().to_ascii_lowercase();
    if kind == "feiniu" {
        "fnos".to_string()
    } else {
        kind
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|value| value.as_millis() as u64)
        .unwrap_or(0)
}

/// 缓存文件名：把源 id 十六进制化，避免路径分隔符 / 大小写文件系统带来的歧义。
fn cache_path(cache_dir: &str, id: &str) -> PathBuf {
    let mut stem = String::with_capacity(id.len().min(96) * 2);
    for byte in id.as_bytes().iter().take(96) {
        stem.push_str(&format!("{byte:02x}"));
    }
    if id.len() > 96 {
        stem.push_str(&format!("-{:016x}", fnv1a(id)));
    }
    if stem.is_empty() {
        stem.push_str("missing");
    }
    Path::new(cache_dir)
        .join(CACHE_SUBDIR)
        .join(format!("{stem}.json"))
}

fn fnv1a(value: &str) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in value.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// 读一个源的缓存；没有文件、内容损坏、类型对不上都返回 `None`。
///
/// 损坏文件改名为 `.corrupt` 留档，避免每次读都解析失败；改名失败也不影响
/// 返回值，下一次成功刷新会直接覆盖。
fn read_entry(path: &Path) -> Option<CachedCounts> {
    let text = fs::read_to_string(path).ok()?;
    match serde_json::from_str::<CachedCounts>(&text) {
        Ok(entry) => Some(entry),
        Err(error) => {
            eprintln!("[stats] 缓存损坏，已忽略：{}（{error}）", path.display());
            let _ = fs::rename(path, path.with_extension("json.corrupt"));
            None
        }
    }
}

/// 上次成功拉到的统计。`cache_dir` 为空表示不读缓存。
pub fn cached(config: &SourceConfig, cache_dir: &str) -> Option<SourceCounts> {
    if cache_dir.trim().is_empty() {
        return None;
    }
    let entry = read_entry(&cache_path(cache_dir, &config.id))?;
    if entry.kind != normalize_kind(&config.kind) || entry.counts.is_empty() {
        return None;
    }
    Some(entry.counts)
}

/// 写缓存。失败不报给调用方：统计结果本身已经拿到了，缓存只是加速。
pub fn store(config: &SourceConfig, cache_dir: &str, counts: &SourceCounts) {
    if cache_dir.trim().is_empty() || counts.is_empty() {
        return;
    }
    let path = cache_path(cache_dir, &config.id);
    let Some(parent) = path.parent() else { return };
    if let Err(error) = fs::create_dir_all(parent) {
        eprintln!("[stats] 无法创建缓存目录：{}（{error}）", parent.display());
        return;
    }
    let entry = CachedCounts {
        kind: normalize_kind(&config.kind),
        counts: *counts,
        updated_at_ms: now_ms(),
    };
    let text = match serde_json::to_string(&entry) {
        Ok(text) => text,
        Err(error) => {
            eprintln!("[stats] 缓存序列化失败：{error}");
            return;
        }
    };

    // 先写临时文件再改名，避免进程中途退出留下半个 JSON。Windows 上
    // rename 不覆盖已存在的目标，先删旧文件。
    static SEQ: AtomicU64 = AtomicU64::new(0);
    let sequence = SEQ.fetch_add(1, Ordering::Relaxed);
    let temp = path.with_extension(format!("json.tmp-{}-{sequence}", std::process::id()));
    if let Err(error) = fs::write(&temp, text) {
        eprintln!("[stats] 缓存写入失败：{}（{error}）", temp.display());
        return;
    }
    let _ = fs::remove_file(&path);
    if let Err(error) = fs::rename(&temp, &path) {
        eprintln!("[stats] 缓存落盘失败：{}（{error}）", path.display());
        let _ = fs::remove_file(&temp);
    }
}

/// 拉一次统计。多线路源按候选顺序登录，第一条成功且拿得到数字的线路胜出。
pub fn fetch(config: &SourceConfig) -> Result<SourceCounts> {
    if !supported(&config.kind) {
        return Err(MediaError::Other("这个源没有库统计".into()));
    }

    let bases = config.line_candidates();
    let mut last_error: Option<MediaError> = None;
    for base in &bases {
        let mut attempt = config.clone();
        attempt.base = base.clone();
        let Some(mut source) = create(&attempt) else {
            last_error = Some(MediaError::Other(format!("不支持的源类型：{}", config.kind)));
            continue;
        };
        match source.login() {
            Ok(()) => match source.counts() {
                Ok(counts) if !counts.is_empty() => return Ok(counts),
                Ok(_) => {
                    last_error = Some(MediaError::Other("服务器没有返回库统计".into()));
                }
                Err(error) => last_error = Some(error),
            },
            Err(error) => last_error = Some(error),
        }
    }

    Err(last_error.unwrap_or_else(|| MediaError::Other("没有可用的线路地址".into())))
}

/// 先看缓存是否还新鲜，不新鲜就联网刷新并写回。
///
/// `max_age_ms <= 0` 表示强制刷新。缓存里的数字在刷新失败时不会被清掉：
/// 界面已经显示着它，等下次成功再更新。
pub fn refresh(config: &SourceConfig, cache_dir: &str, max_age_ms: i64) -> Result<SourceCounts> {
    refresh_with(config, cache_dir, max_age_ms, None)
}

/// 带实例复用的刷新：调用方手里有该源已登录的实例（如 hub 已连上的那个）时，
/// 直接用实例调 [`MediaSource::counts`]；没有可复用实例才走 [`fetch`] 新建登录。
///
/// 为什么必须复用：部分服务端（实测）对「同 DeviceId
/// 重新登录」会轮换 token 并立即作废旧 token。统计刷新若另起一个实例重新
/// 登录（同一配置 → 同一 DeviceId），就会把浏览在用的实例的 token 顶掉，
/// 之后浏览全部 401。复用实例从根上消除这条自伤路径。
///
/// 实例的 `counts()` 失败时错误直接上抛、**不**退回新建登录——退回就又踩回
/// 「顶掉 token」的路径；界面保留旧缓存数字，下次刷新再试。
pub fn refresh_with(
    config: &SourceConfig,
    cache_dir: &str,
    max_age_ms: i64,
    instance: Option<&dyn MediaSource>,
) -> Result<SourceCounts> {
    if !supported(&config.kind) {
        return Err(MediaError::Other("这个源没有库统计".into()));
    }

    if max_age_ms > 0 && !cache_dir.trim().is_empty() {
        let path = cache_path(cache_dir, &config.id);
        if let Some(entry) = read_entry(&path) {
            let fresh = entry.kind == normalize_kind(&config.kind)
                && !entry.counts.is_empty()
                && now_ms().saturating_sub(entry.updated_at_ms) <= max_age_ms as u64;
            if fresh {
                return Ok(entry.counts);
            }
        }
    }

    let counts = match reusable(config, instance) {
        Some(source) => source.counts()?,
        None => fetch(config)?,
    };
    store(config, cache_dir, &counts);
    Ok(counts)
}

/// 实例能否给这份配置复用：类型必须一致（源改过类型就不能再用旧实例的
/// 统计口径）。不一致视同「没有实例」，走新建登录的老路径。
fn reusable<'a>(
    config: &SourceConfig,
    instance: Option<&'a dyn MediaSource>,
) -> Option<&'a dyn MediaSource> {
    let source = instance?;
    (normalize_kind(source.kind()) == normalize_kind(&config.kind)).then_some(source)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn config(id: &str, kind: &str) -> SourceConfig {
        SourceConfig {
            id: id.into(),
            name: "源".into(),
            kind: kind.into(),
            base: "http://127.0.0.1:1".into(),
            username: String::new(),
            password: String::new(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: Vec::new(),
            line_names: BTreeMap::new(),
            ..SourceConfig::default()
        }
    }

    #[test]
    fn cache_roundtrips_and_is_scoped_by_source() {
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let first = config("s-1", "emby");
        let second = config("s-2", "plex");
        store(&first, &dir, &SourceCounts::new(Some(10), Some(4)));
        store(&second, &dir, &SourceCounts::new(None, Some(9)));

        assert_eq!(cached(&first, &dir), Some(SourceCounts::new(Some(10), Some(4))));
        assert_eq!(cached(&second, &dir), Some(SourceCounts::new(None, Some(9))));
        // feiniu 是 fnos 的旧别名，不能因为类型字符串不同就丢缓存。
        let fnos = config("s-3", "fnos");
        store(&fnos, &dir, &SourceCounts::new(Some(2), Some(1)));
        let legacy = config("s-3", "feiniu");
        assert_eq!(cached(&legacy, &dir), Some(SourceCounts::new(Some(2), Some(1))));
    }

    #[test]
    fn corrupt_cache_falls_back_and_can_be_rebuilt() {
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let source = config("broken", "jellyfin");
        let path = cache_path(&dir, &source.id);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(&path, "{not json").unwrap();

        assert_eq!(cached(&source, &dir), None, "坏缓存要当作没有");
        assert!(path.with_extension("json.corrupt").exists(), "坏文件应留档");

        store(&source, &dir, &SourceCounts::new(Some(1), Some(2)));
        assert_eq!(cached(&source, &dir), Some(SourceCounts::new(Some(1), Some(2))));
    }

    #[test]
    fn changing_kind_invalidates_cache() {
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let source = config("same-id", "emby");
        store(&source, &dir, &SourceCounts::new(Some(3), None));

        let changed = config("same-id", "plex");
        assert_eq!(cached(&changed, &dir), None);
    }

    #[test]
    fn empty_counts_are_not_cached_and_unsupported_sources_fail_fast() {
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let source = config("empty", "emby");
        store(&source, &dir, &SourceCounts::default());
        assert_eq!(cached(&source, &dir), None);

        let local = config("local", "local");
        assert!(fetch(&local).is_err());
        assert!(refresh(&local, &dir, 0).is_err());
    }

    #[test]
    fn source_id_is_path_safe() {
        let path = cache_path("/tmp/cache", "../evil/id");
        assert!(path.starts_with("/tmp/cache"));
        let name = path.file_name().unwrap().to_string_lossy();
        assert!(!name.contains('/'), "{name}");
        assert!(name.ends_with(".json"), "{name}");
    }

    // —— refresh_with：统计刷新复用已登录实例 ——
    //
    // 背景：部分服务端对「同 DeviceId 重新登录」会轮换 token 并立即作废旧
    // token，统计刷新若另起实例重新登录，会把浏览在用的 token 顶掉。
    // 复用实例的刷新必须只发 counts 请求、绝不再登录。

    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::sync::Mutex;

    /// 按请求路径应答的迷你服务器：登录、统计可分别控制成败，并记录收到的请求。
    fn stats_mock(counts_ok: bool) -> (String, std::sync::Arc<Mutex<Vec<String>>>) {
        let requests = std::sync::Arc::new(Mutex::new(Vec::new()));
        let recorded = std::sync::Arc::clone(&requests);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = format!("http://{}", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut request = Vec::new();
                let mut buffer = [0_u8; 1024];
                // 先读完整请求头（\r\n\r\n 分界），再按 Content-Length 把体读完
                //（登录是 POST，带体）。
                let mut header_end = None;
                let mut content_length = 0usize;
                loop {
                    let Ok(read) = stream.read(&mut buffer) else { break };
                    if read == 0 {
                        break;
                    }
                    request.extend_from_slice(&buffer[..read]);
                    if let Some(end) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = Some(end);
                        let headers = String::from_utf8_lossy(&request[..end]).into_owned();
                        content_length = headers
                            .lines()
                            .find_map(|line| {
                                let (name, value) = line.split_once(':')?;
                                name.eq_ignore_ascii_case("content-length")
                                    .then(|| value.trim().parse::<usize>().unwrap_or(0))
                            })
                            .unwrap_or(0);
                        break;
                    }
                }
                if let Some(end) = header_end {
                    while request.len() < end + 4 + content_length {
                        let Ok(read) = stream.read(&mut buffer) else { break };
                        if read == 0 {
                            break;
                        }
                        request.extend_from_slice(&buffer[..read]);
                    }
                }
                let text = String::from_utf8_lossy(&request).into_owned();
                let first_line = text.lines().next().unwrap_or_default().to_string();
                recorded.lock().unwrap().push(first_line.clone());

                let (status, body) = if first_line.contains("/Users/AuthenticateByName") {
                    (
                        "200 OK",
                        r#"{"AccessToken":"mock-token","User":{"Id":"user-1"}}"#.to_string(),
                    )
                } else if first_line.contains("/Items/Counts") {
                    if counts_ok {
                        ("200 OK", r#"{"MovieCount":7,"SeriesCount":3}"#.to_string())
                    } else {
                        ("500 Internal Server Error", r#"{"Error":"boom"}"#.to_string())
                    }
                } else {
                    ("404 Not Found", "{}".to_string())
                };
                let _ = write!(
                    stream,
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.flush();
            }
        });
        (address, requests)
    }

    fn emby_config(id: &str, base: &str) -> SourceConfig {
        SourceConfig {
            id: id.into(),
            name: "源".into(),
            kind: "emby".into(),
            base: base.into(),
            username: "tester".into(),
            password: "secret".into(),
            ..SourceConfig::default()
        }
    }

    fn count_logins(requests: &Mutex<Vec<String>>) -> usize {
        requests
            .lock()
            .unwrap()
            .iter()
            .filter(|line| line.contains("/Users/AuthenticateByName"))
            .count()
    }

    /// 有已登录实例时：counts 直接用实例拿，全程不再发生第二次登录
    /// （否则同 DeviceId 重登会把浏览在用的 token 顶掉）。
    #[test]
    fn refresh_with_instance_reuses_it_without_relogin() {
        let (base, requests) = stats_mock(true);
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let config = emby_config("reuse-1", &base);

        let mut source = create(&config).expect("emby 源应能创建");
        source.login().unwrap();
        assert_eq!(count_logins(&requests), 1);

        let counts = refresh_with(&config, &dir, 0, Some(&*source)).unwrap();
        assert_eq!(counts, SourceCounts::new(Some(7), Some(3)));
        assert_eq!(count_logins(&requests), 1, "复用实例不该再登录");
        assert!(requests
            .lock()
            .unwrap()
            .iter()
            .any(|line| line.contains("/Items/Counts")));
        // 结果照常写缓存。
        assert_eq!(cached(&config, &dir), Some(SourceCounts::new(Some(7), Some(3))));
    }

    /// 没有实例时保持老行为：新建实例登录再拿统计。
    #[test]
    fn refresh_without_instance_falls_back_to_new_login() {
        let (base, requests) = stats_mock(true);
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let config = emby_config("reuse-2", &base);

        let counts = refresh_with(&config, &dir, 0, None).unwrap();
        assert_eq!(counts, SourceCounts::new(Some(7), Some(3)));
        assert_eq!(count_logins(&requests), 1, "新建路径应登录一次");
    }

    /// 实例类型与配置不一致（源改过类型）：视同没有实例，走新建登录。
    #[test]
    fn refresh_with_mismatched_kind_falls_back() {
        let (base, requests) = stats_mock(true);
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let config = emby_config("reuse-3", &base);

        let mut source = create(&config).unwrap();
        source.login().unwrap();

        // 配置改成 jellyfin：emby 实例不能拿来当 jellyfin 源用。
        let mut changed = config.clone();
        changed.kind = "jellyfin".into();
        let counts = refresh_with(&changed, &dir, 0, Some(&*source)).unwrap();
        assert_eq!(counts, SourceCounts::new(Some(7), Some(3)));
        // 原有 emby 登录 1 次 + 新建 jellyfin 登录 1 次。
        assert_eq!(count_logins(&requests), 2);
    }

    /// 实例的 counts 失败：错误上抛、不退回新建登录（退回就又踩顶 token 的路径）。
    #[test]
    fn refresh_with_instance_failure_does_not_fall_back_to_login() {
        let (base, requests) = stats_mock(false);
        let dir = tempfile::tempdir().unwrap();
        let dir = dir.path().to_string_lossy();
        let config = emby_config("reuse-4", &base);

        let mut source = create(&config).unwrap();
        source.login().unwrap();
        let logins_before = count_logins(&requests);

        let err = refresh_with(&config, &dir, 0, Some(&*source)).unwrap_err();
        assert!(err.to_string().contains("boom"), "实际：{err}");
        assert_eq!(count_logins(&requests), logins_before, "失败后不该再登录");
    }
}
