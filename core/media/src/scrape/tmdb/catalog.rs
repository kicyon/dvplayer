use super::*;
use serde_json::{json, Value};
use super::store::{Art, TmdbCache};

pub(super) fn safe_image(path: &str, size: &str) -> bool {
    matches!(
        size,
        "w92" | "w154" | "w185" | "w300" | "w342" | "w500" | "w780" | "w1280" | "original"
    ) && path.len() <= 180
        && path
            .strip_prefix('/')
            .and_then(|p| p.split_once('.'))
            .is_some_and(|(stem, ext)| {
                !stem.is_empty()
                    && stem
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
                    && matches!(ext, "jpg" | "jpeg" | "png" | "webp")
            })
}
fn find_existing(data: &Value) -> Option<String> {
    data["file"]
        .as_str()
        .filter(|path| std::path::Path::new(path).is_file())
        .map(str::to_owned)
}

fn candidate(item: SearchItem) -> Value {
    let date = item.release_date.or(item.first_air_date);
    let year = date
        .as_deref()
        .and_then(|s| s.get(..4))
        .and_then(|s| s.parse::<i32>().ok());
    json!({"id":item.id,"title":item.title.or(item.name),"originalTitle":item.original_title.or(item.original_name),"year":year,"overview":item.overview,"rating":item.vote_average,"posterPath":item.poster_path})
}
impl TmdbClient {
    fn catalog_json(&self, resource: &str, localized: bool) -> Result<Value, String> {
        let mut url = reqwest::Url::parse(&format!("{}/{resource}", self.api_root))
            .map_err(|_| "TMDB 地址错误")?;
        url.query_pairs_mut().append_pair("api_key", &self.api_key);
        if localized {
            url.query_pairs_mut()
                .append_pair("language", &self.language);
        }
        if resource != "authentication" {
            if let Some(metrics) = &self.metrics {
                metrics.scrape_details_request();
            }
        }
        serde_json::from_slice(&self.get(&url)?).map_err(|_| "TMDB 返回格式不正确".into())
    }
    pub(crate) fn test_connection(&self) -> Result<(), String> {
        let data = self.catalog_json("authentication", false)?;
        if data["success"] == true {
            Ok(())
        } else {
            Err("TMDB 身份验证失败".into())
        }
    }
    pub(crate) fn candidates(
        &self,
        kind: &str,
        title: &str,
        year: Option<i32>,
    ) -> Result<Vec<Value>, String> {
        let mut result: Vec<_> = self
            .search_items(title, year, kind == "tv")?
            .into_iter()
            .take(20)
            .map(candidate)
            .filter(|v| v["id"].as_i64().is_some_and(|i| i > 0) && v["title"].is_string())
            .collect();
        let wanted = normalize_key(title);
        result.sort_by_key(|v| {
            (
                !["title", "originalTitle"]
                    .iter()
                    .any(|k| normalize_key(v[k].as_str().unwrap_or_default()) == wanted),
                year.is_some_and(|y| v["year"] != y),
            )
        });
        Ok(result)
    }
    pub(crate) fn details(&self, kind: &str, id: i64) -> Result<Value, String> {
        let mut v = self.catalog_json(&format!("{kind}/{id}"), true)?;
        let language = v["original_language"].take();
        let backdrop = v["backdrop_path"].take();
        let mut d = candidate(serde_json::from_value(v).map_err(|_| "TMDB 详情格式错误")?);
        d["originalLanguage"] = language;
        d["backdropPath"] = backdrop;
        Ok(d)
    }
    pub(crate) fn posters(&self, kind: &str, id: i64) -> Result<Vec<Value>, String> {
        // 不传 language，保留原语言和无语言版本供用户手选。
        let data = self.catalog_json(&format!("{kind}/{id}/images"), false)?;
        let mut posters:Vec<_>=data["posters"].as_array().ok_or("TMDB 海报列表格式错误")?.iter().filter(|p|p["file_path"].as_str().is_some_and(|s|safe_image(s,"w185"))).map(|p|json!({"path":p["file_path"],"language":p["iso_639_1"],"width":p["width"],"height":p["height"],"rating":p["vote_average"]})).collect();
        posters.sort_by_key(|p| {
            std::cmp::Reverse((
                p["width"].as_u64().unwrap_or(0),
                (p["rating"].as_f64().unwrap_or(0.0) * 100.) as i64,
            ))
        });
        Ok(posters)
    }
    pub(crate) fn episode_meta(
        &self,
        id: i64,
        season: i32,
        episode: i32,
    ) -> Result<(Option<String>, Option<String>), String> {
        let data =
            self.catalog_json(&format!("tv/{id}/season/{season}/episode/{episode}"), true)?;
        let still = data["still_path"].as_str().map(str::to_owned);
        let title = data["name"]
            .as_str()
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .map(str::to_owned);
        Ok((still, title))
    }
    pub(crate) fn details_cached(
        &self,
        cache: &TmdbCache,
        kind: &str,
        id: i64,
        fresh: bool,
    ) -> Result<Value, String> {
        let key = store::details_key(kind, id, &self.language);
        if !fresh {
            if let Some(data) = cache.get(&key, store::DETAIL_TTL) {
                if let Some(metrics) = &self.metrics {
                    metrics.scrape_cache_hit();
                }
                return Ok(data);
            }
        }
        #[cfg(test)]
        self::test_seam::maybe_pause();
        let (data, joined) = cache.single_flight(&key, || {
            // double-check：「外层 cache.get 未命中 → 本 flight 注册」并非原子，
            // 同键 flight 可能恰在间隙内整体完成（put 先于在途表移除）。复查
            // 缓存避免重复请求；以 !fresh 镜像外层检查，不影响 Mode::Force。
            if !fresh {
                if let Some(data) = cache.get(&key, store::DETAIL_TTL) {
                    if let Some(metrics) = &self.metrics {
                        metrics.scrape_cache_hit();
                    }
                    return Ok(data);
                }
            }
            match self.details(kind, id) {
                Ok(data) => {
                    cache.put(&key, &data);
                    Ok(data)
                }
                // 请求失败时用过期条目兜底，离线也能看已知资料。
                Err(err) => cache.stale(&key).ok_or(err),
            }
        })?;
        if joined {
            if let Some(metrics) = &self.metrics {
                metrics.scrape_cache_hit();
            }
        }
        Ok(data)
    }

    pub(crate) fn posters_cached(
        &self,
        cache: &TmdbCache,
        kind: &str,
        id: i64,
        fresh: bool,
    ) -> Result<Vec<Value>, String> {
        let key = store::posters_key(kind, id);
        if !fresh {
            if let Some(Value::Array(rows)) = cache.get(&key, store::DETAIL_TTL) {
                if let Some(metrics) = &self.metrics {
                    metrics.scrape_cache_hit();
                }
                return Ok(rows);
            }
        }
        let (value, joined) = cache.single_flight(&key, || {
            // double-check：同键 flight 可能恰在「外层未命中 → flight 注册」间隙内
            // 整体完成（见 details_cached）；复查命中则不再发请求。
            if !fresh {
                if let Some(Value::Array(rows)) = cache.get(&key, store::DETAIL_TTL) {
                    if let Some(metrics) = &self.metrics {
                        metrics.scrape_cache_hit();
                    }
                    return Ok(Value::Array(rows));
                }
            }
            match self.posters(kind, id) {
                Ok(rows) => {
                    let value = Value::Array(rows);
                    cache.put(&key, &value);
                    Ok(value)
                }
                Err(err) => match cache.stale(&key) {
                    Some(Value::Array(rows)) => Ok(Value::Array(rows)),
                    _ => Err(err),
                },
            }
        })?;
        if joined {
            if let Some(metrics) = &self.metrics {
                metrics.scrape_cache_hit();
            }
        }
        match value {
            Value::Array(rows) => Ok(rows),
            _ => Err("TMDB 海报列表格式错误".into()),
        }
    }

    pub(crate) fn episode_cached(
        &self,
        cache: &TmdbCache,
        id: i64,
        season: i32,
        episode: i32,
        fresh: bool,
    ) -> Result<(Option<String>, Option<String>), String> {
        let key = store::still_key(id, season, episode, &self.language);
        let cached = |data: &Value| {
            (
                data["stillPath"].as_str().map(str::to_owned),
                data["name"].as_str().map(str::to_owned),
            )
        };
        if !fresh {
            if let Some(data) = cache.get(&key, store::DETAIL_TTL) {
                // 旧缓存里没有分集标题，当作未命中重取一次。
                if data.get("name").is_some() {
                    if let Some(metrics) = &self.metrics {
                        metrics.scrape_cache_hit();
                    }
                    return Ok(cached(&data));
                }
            }
        }
        let (data, joined) = cache.single_flight(&key, || {
            // double-check：镜像外层检查——旧缓存里没有分集标题的条目仍当作未命中。
            if !fresh {
                if let Some(data) = cache.get(&key, store::DETAIL_TTL) {
                    if data.get("name").is_some() {
                        if let Some(metrics) = &self.metrics {
                            metrics.scrape_cache_hit();
                        }
                        return Ok(data);
                    }
                }
            }
            match self.episode_meta(id, season, episode) {
                Ok((still, name)) => {
                    let data = json!({"stillPath": still, "name": name});
                    cache.put(&key, &data);
                    Ok(data)
                }
                Err(err) => match cache.stale(&key) {
                    Some(data) => Ok(data),
                    None => Err(err),
                },
            }
        })?;
        if joined {
            if let Some(metrics) = &self.metrics {
                metrics.scrape_cache_hit();
            }
        }
        Ok(cached(&data))
    }

    pub(crate) fn candidates_cached(
        &self,
        cache: &TmdbCache,
        kind: &str,
        title: &str,
        year: Option<i32>,
        fresh: bool,
    ) -> Result<Vec<Value>, String> {
        let key = store::search_key(kind, title, year, &self.language);
        if !fresh {
            if let Some(Value::Array(rows)) = cache.get(&key, store::SEARCH_TTL) {
                if let Some(metrics) = &self.metrics {
                    metrics.scrape_cache_hit();
                }
                return Ok(rows);
            }
        }
        let (value, joined) = cache.single_flight(&key, || {
            // double-check：同键 flight 可能恰在「外层未命中 → flight 注册」间隙内
            // 整体完成（见 details_cached）；复查命中则不再发请求。
            if !fresh {
                if let Some(Value::Array(rows)) = cache.get(&key, store::SEARCH_TTL) {
                    if let Some(metrics) = &self.metrics {
                        metrics.scrape_cache_hit();
                    }
                    return Ok(Value::Array(rows));
                }
            }
            match self.candidates(kind, title, year) {
                Ok(rows) => {
                    let value = Value::Array(rows);
                    cache.put(&key, &value);
                    Ok(value)
                }
                Err(err) => match cache.stale(&key) {
                    Some(Value::Array(rows)) => Ok(Value::Array(rows)),
                    _ => Err(err),
                },
            }
        })?;
        if joined {
            if let Some(metrics) = &self.metrics {
                metrics.scrape_cache_hit();
            }
        }
        match value {
            Value::Array(rows) => Ok(rows),
            _ => Err("TMDB 返回格式不正确".into()),
        }
    }

    /// 已下载过的图片直接复用；文件本身按内容哈希落在 `scrape-cache/posters`，跨库共用。
    pub(crate) fn image_cached(
        &self,
        files: &ScrapeCache,
        cache: &TmdbCache,
        art: &Art<'_>,
        path: &str,
        fresh: bool,
    ) -> Result<String, String> {
        let key = store::image_key(art, path);
        if !fresh {
            if let Some(data) = cache.get(&key, store::IMAGE_TTL) {
                if let Some(existing) = find_existing(&data) {
                    if let Some(metrics) = &self.metrics {
                        metrics.scrape_cache_hit();
                    }
                    return Ok(existing);
                }
            }
        }
        let (data, joined) = cache.single_flight(&key, || {
            // double-check：镜像外层检查——复查命中且文件仍在磁盘上则直接复用。
            if !fresh {
                if let Some(data) = cache.get(&key, store::IMAGE_TTL) {
                    if let Some(existing) = find_existing(&data) {
                        if let Some(metrics) = &self.metrics {
                            metrics.scrape_cache_hit();
                        }
                        return Ok(json!({"file": existing}));
                    }
                }
            }
            match self.image(files, path, art.size) {
                Ok(file) => {
                    let data = json!({"file": file});
                    cache.put(&key, &data);
                    Ok(data)
                }
                Err(err) => match cache.stale(&key).as_ref().and_then(find_existing) {
                    Some(existing) => Ok(json!({"file": existing})),
                    None => Err(err),
                },
            }
        })?;
        if joined {
            if let Some(metrics) = &self.metrics {
                metrics.scrape_cache_hit();
            }
        }
        find_existing(&data).ok_or_else(|| "海报下载失败，请稍后重试".into())
    }

    pub(crate) fn image(
        &self,
        cache: &ScrapeCache,
        path: &str,
        size: &str,
    ) -> Result<String, String> {
        let (bytes, ext) = self
            .download_image(path, size)?
            .ok_or("海报下载失败，请稍后重试")?;
        let file = cache
            .store_bytes(FileKind::Poster, &bytes, ext)
            .ok_or("海报无法缓存")?;
        let target = cache.absolute_path(&file);
        if !target.is_file() {
            return Err("海报写入失败，请检查磁盘空间".into());
        }
        Ok(target.to_string_lossy().into_owned())
    }
}

/// cfg(test) 测试缝：让回归测试能确定性地构造「外层 cache.get 未命中 → 同键
/// flight 整体完成（put→publish→drop）→ 本 flight 才注册」的 straddle 交错
/// （生产里靠长时间抢占才会发生，测试无法用 sleep 可靠复现）。仅测试构建
/// 编译，对生产行为零影响。
///
/// 暂停开关用 thread_local 而非全局开关：测试套件并行运行，其它测试线程也会
/// 调用 details_cached，全局开关会误暂停它们；thread_local 保证只暂停被测线程。
///
/// 代码库中同类的测试注入缝：`catalog::scraping::batch::run_with_client`（scrape
/// 管线测试所用注入缝）、tmdb.rs 的 `rate_per_sec`/`reset_rate_test`。
/// 用法见 `catalog::tests::scrape_pipeline_tests` 的回归测试。
#[cfg(test)]
pub(crate) mod test_seam {
    use std::cell::Cell;
    use std::sync::{Condvar, Mutex};
    use std::time::{Duration, Instant};

    thread_local! {
        /// 本线程下一次进入 details_cached 时，在缝上暂停一次。
        static PAUSE_ME: Cell<bool> = const { Cell::new(false) };
    }

    /// (受害线程已暂停, 已放行)
    static STATE: Mutex<(bool, bool)> = Mutex::new((false, false));
    static WAKE: Condvar = Condvar::new();

    /// 复位缝状态（每个回归测试开头调用一次）。
    pub(crate) fn reset() {
        *STATE.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = (false, false);
    }

    /// 在即将调用 details_cached 的线程上启用一次性暂停。
    pub(crate) fn arm_on_this_thread() {
        PAUSE_ME.with(|flag| flag.set(true));
    }

    /// details_cached 进入 single_flight 前调用：被 arm 的线程在此阻塞，
    /// 直到 [`release`] 放行；未 arm 的线程直接返回。
    pub(crate) fn maybe_pause() {
        let armed = PAUSE_ME.with(|flag| {
            let value = flag.get();
            flag.set(false);
            value
        });
        if !armed {
            return;
        }
        let mut state = STATE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        state.0 = true;
        WAKE.notify_all();
        while !state.1 {
            state = WAKE.wait(state).unwrap_or_else(|poisoned| poisoned.into_inner());
        }
    }

    /// 阻塞直到受害线程已在缝上暂停（其外层 cache.get 已发生且未命中）。
    pub(crate) fn wait_until_paused() {
        let mut state = STATE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let deadline = Instant::now() + Duration::from_secs(30);
        while !state.0 {
            let now = Instant::now();
            if now >= deadline {
                panic!("test seam 超时：受害线程未到达暂停点");
            }
            let (next, _) = WAKE
                .wait_timeout(state, deadline - now)
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            state = next;
        }
    }

    /// 放行受害线程。
    pub(crate) fn release() {
        let mut state = STATE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        state.1 = true;
        WAKE.notify_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_url_and_path_injection() {
        for p in [
            "//host/a.jpg",
            "/../a.jpg",
            "/a.jpg?token=1",
            "/a.svg",
            "https://example.com/x.jpg",
        ] {
            assert!(!safe_image(p, "w780"));
        }
        assert!(safe_image("/Abc123.jpg", "original"));
        assert!(!safe_image("/a.jpg", "../.."));
    }
}
