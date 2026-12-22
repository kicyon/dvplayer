//! 可选的 TMDB 联网刮削。
//!
//! 只手动刮削显式开启时才用；不开不产生任何请求。请求串行、带超时和大小
//! 上限，失败只影响当前条目。API Key 来自三端已有的 TMDB 设置，不进日志。

use std::collections::HashMap;
use std::io::Read;
use std::sync::{Arc, Condvar, LazyLock, Mutex, Weak};
use std::time::{Duration, Instant};

use serde::Deserialize;

use super::cache::{CachedScrape, FileKind, ScrapeCache};
use crate::metrics::TaskMetrics;
use crate::text::normalize_key;

const API_ROOT: &str = "https://api.themoviedb.org/3";
const IMAGE_ROOT: &str = "https://image.tmdb.org/t/p";
mod catalog;
mod store;
pub(crate) use store::{Art, TmdbCache};
#[cfg(test)]
pub(crate) use catalog::test_seam;
const MAX_API_BYTES: usize = 2 * 1024 * 1024;
const MAX_POSTER_BYTES: u64 = 8 * 1024 * 1024;
const TIMEOUT: Duration = Duration::from_secs(8);
/// 初始目标速率（req/s）；连续成功后逐步升到 [`TMDB_RATE_MAX`]。
const TMDB_RATE_START: f64 = 20.0;
const TMDB_RATE_MAX: f64 = 30.0;
const TMDB_RATE_RAMP_STEP: f64 = 5.0;
const TMDB_RATE_RAMP_SUCCESSES: u32 = 20;
const TMDB_RATE_FLOOR: f64 = 5.0;
const TMDB_COOLDOWN_DEFAULT: Duration = Duration::from_secs(30);
const TMDB_COOLDOWN_MAX: Duration = Duration::from_secs(600);

#[derive(Debug, Clone)]
struct TmdbHttpError {
    status: Option<u16>,
    retry_after: Option<Duration>,
    retryable: bool,
}

impl TmdbHttpError {
    fn status(status: u16, retry_after: Option<Duration>) -> Self {
        Self {
            status: Some(status),
            retry_after,
            retryable: status == 429 || status >= 500,
        }
    }

    fn timeout() -> Self {
        Self {
            status: None,
            retry_after: None,
            retryable: true,
        }
    }

    fn message(&self, prefix: &str) -> String {
        match self.status {
            Some(status) => {
                let retry = if self.retryable {
                    self.retry_after.map(|wait| {
                        format!("（{} 秒后可重试）", wait.as_secs().max(1))
                    })
                } else {
                    None
                };
                format!(
                    "{prefix} HTTP {status}{}",
                    retry.unwrap_or_default()
                )
            }
            None => prefix.to_owned(),
        }
    }
}

struct RateState {
    rate: f64,
    next_slot: Instant,
    cooldown_until: Instant,
    consecutive_ok: u32,
}

struct TmdbLimiter {
    state: Mutex<RateState>,
    wake: Condvar,
    max_rate: f64,
}

fn key_hash(value: &str) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in value.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x100_0000_01b3);
    }
    hash
}

static LIMITERS: LazyLock<Mutex<HashMap<String, Weak<TmdbLimiter>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

fn limiter_for(api_key: &str, api_root: &str) -> Arc<TmdbLimiter> {
    // 同一个 API key + API host 全进程共用一个速率池，避免多任务叠加超限；
    // 键里只保留 key 的哈希，不把 API key 写进全局表。
    let key = format!("{}#{:016x}", api_root, key_hash(api_key));
    let mut limiters = LIMITERS
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(existing) = limiters.get(&key).and_then(Weak::upgrade) {
        return existing;
    }
    let limiter = Arc::new(TmdbLimiter::with_rate(TMDB_RATE_START, TMDB_RATE_MAX));
    limiters.insert(key, Arc::downgrade(&limiter));
    if limiters.len() > 32 {
        limiters.retain(|_, value| value.strong_count() > 0);
    }
    limiter
}

impl TmdbLimiter {
    fn with_rate(start_rate: f64, max_rate: f64) -> Self {
        let now = Instant::now();
        Self {
            state: Mutex::new(RateState {
                rate: start_rate,
                next_slot: now,
                cooldown_until: now,
                consecutive_ok: 0,
            }),
            wake: Condvar::new(),
            max_rate,
        }
    }

    fn interval(rate: f64) -> Duration {
        Duration::from_secs_f64(1.0 / rate.max(TMDB_RATE_FLOOR))
    }

    fn acquire(&self) -> Result<(), String> {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        loop {
            let now = Instant::now();
            if state.cooldown_until > now {
                let remaining = state.cooldown_until.saturating_duration_since(now);
                return Err(format!(
                    "TMDB 返回 HTTP 429（冷却中，{} 秒后可重试）",
                    remaining.as_secs().max(1)
                ));
            }
            if state.next_slot <= now {
                state.next_slot = now + Self::interval(state.rate);
                return Ok(());
            }
            let wait = state.next_slot.saturating_duration_since(now);
            let (guard, _) = self
                .wake
                .wait_timeout(state, wait)
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            state = guard;
        }
    }

    fn on_response(&self, status: u16, retry_after: Option<Duration>) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let now = Instant::now();
        if status == 429 {
            state.rate = (state.rate * 0.5).max(TMDB_RATE_FLOOR);
            state.consecutive_ok = 0;
            let wait = retry_after
                .unwrap_or(TMDB_COOLDOWN_DEFAULT)
                .clamp(Duration::from_secs(1), TMDB_COOLDOWN_MAX);
            let until = now + wait;
            if until > state.cooldown_until {
                state.cooldown_until = until;
            }
            self.wake.notify_all();
        } else if status == 401 || status == 403 {
            state.consecutive_ok = 0;
        } else if (200..300).contains(&status) {
            state.consecutive_ok = state.consecutive_ok.saturating_add(1);
            if state.consecutive_ok >= TMDB_RATE_RAMP_SUCCESSES {
                state.consecutive_ok = 0;
                state.rate = (state.rate + TMDB_RATE_RAMP_STEP)
                    .min(self.max_rate)
                    .max(state.rate.min(self.max_rate));
            }
        } else {
            state.consecutive_ok = 0;
        }
    }

    fn cooldown_remaining(&self) -> Duration {
        let state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.cooldown_until.saturating_duration_since(Instant::now())
    }

    #[cfg(test)]
    fn rate_per_sec(&self) -> f64 {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .rate
    }

    #[cfg(test)]
    fn reset_rate_test(&self) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.rate = TMDB_RATE_START.min(self.max_rate);
        state.consecutive_ok = 0;
        state.next_slot = Instant::now();
        state.cooldown_until = Instant::now();
    }
}

pub struct TmdbClient {
    api_key: String,
    language: String,
    api_root: String,
    image_root: String,
    http: reqwest::blocking::Client,
    metrics: Option<Arc<TaskMetrics>>,
    limiter: Arc<TmdbLimiter>,
}

#[derive(Debug, Clone, PartialEq)]
struct Match {
    id: i64,
    title: String,
    original_title: Option<String>,
    overview: Option<String>,
    year: Option<i32>,
    rating: Option<f64>,
    poster_path: Option<String>,
}

impl TmdbClient {
    pub fn new(api_key: &str, language: &str, proxy: &str) -> Self {
        let mut builder = reqwest::blocking::Client::builder()
            .timeout(TIMEOUT)
            .connect_timeout(Duration::from_secs(5))
            .redirect(reqwest::redirect::Policy::limited(3));
        if let Some(proxy) = crate::sources::normalize_proxy(proxy) {
            if let Ok(proxy) = reqwest::Proxy::all(&proxy) {
                builder = builder.proxy(proxy);
            }
        }
        let http = builder
            .build()
            .unwrap_or_else(|_| reqwest::blocking::Client::new());
        let api_root = API_ROOT.to_owned();
        let limiter = limiter_for(api_key, &api_root);
        Self {
            api_key: api_key.to_owned(),
            language: language.to_owned(),
            api_root,
            image_root: IMAGE_ROOT.to_owned(),
            http,
            metrics: None,
            limiter,
        }
    }

    pub(crate) fn with_metrics(mut self, metrics: Arc<TaskMetrics>) -> Self {
        self.metrics = Some(metrics);
        self
    }

    pub(crate) fn language(&self) -> &str {
        &self.language
    }

    #[cfg(test)]
    pub(crate) fn with_endpoints(mut self, api_root: &str, image_root: &str) -> Self {
        self.api_root = api_root.to_owned();
        self.image_root = image_root.to_owned();
        self.limiter = limiter_for(&self.api_key, &self.api_root);
        self
    }

    pub(crate) fn cooldown_remaining(&self) -> Duration {
        self.limiter.cooldown_remaining()
    }

    #[cfg(test)]
    pub(crate) fn with_rate_limits(mut self, start: f64, max: f64) -> Self {
        self.limiter = Arc::new(TmdbLimiter::with_rate(start, max));
        self
    }

    fn record_status(&self, status: u16) {
        let Some(metrics) = &self.metrics else { return };
        if status == 429 {
            metrics.scrape_rate_limited();
        } else if status == 401 || status == 403 {
            metrics.scrape_auth_failed();
        }
    }

    fn retry_after(response: &reqwest::blocking::Response) -> Option<Duration> {
        response
            .headers()
            .get(reqwest::header::RETRY_AFTER)?
            .to_str()
            .ok()?
            .trim()
            .parse::<u64>()
            .ok()
            .map(Duration::from_secs)
    }

    /// `enrich` 的海报写盘版本；手动刮削走这个入口。
    pub fn enrich_with_cache(
        &self,
        cache: &ScrapeCache,
        entry: &mut CachedScrape,
        kind: Option<&str>,
    ) -> Result<bool, String> {
        let Some(title) = entry
            .title
            .clone()
            .or_else(|| entry.original_title.clone())
            .filter(|title| !title.trim().is_empty())
        else {
            return Ok(false);
        };
        let is_tv = kind.is_some_and(|kind| kind.eq_ignore_ascii_case("tv"))
            || entry.season.is_some()
            || entry.episode.is_some();
        let Some(found) = self.search(&title, entry.year, is_tv)? else {
            return Ok(false);
        };

        entry.tmdb_id = Some(found.id.to_string());
        if entry.title.as_deref().unwrap_or("").trim().is_empty() {
            entry.title = Some(found.title.clone());
        }
        if entry.original_title.is_none() {
            entry.original_title = found.original_title;
        }
        if entry.overview.is_none() {
            entry.overview = found.overview;
        }
        if entry.year.is_none() {
            entry.year = found.year;
        }
        if entry.rating.is_none() {
            entry.rating = found.rating;
        }
        if entry.poster.is_none() {
            if let Some(path) = found.poster_path.as_deref() {
                if let Some((bytes, ext)) = self.download_poster(path)? {
                    entry.poster = cache.store_bytes(FileKind::Poster, &bytes, ext);
                }
            }
        }
        Ok(true)
    }

    fn search(&self, title: &str, year: Option<i32>, is_tv: bool) -> Result<Option<Match>, String> {
        Ok(pick(
            self.search_items(title, year, is_tv)?,
            title,
            year,
            is_tv,
        ))
    }

    fn search_items(
        &self,
        title: &str,
        year: Option<i32>,
        is_tv: bool,
    ) -> Result<Vec<SearchItem>, String> {
        let path = if is_tv { "search/tv" } else { "search/movie" };
        let mut url = reqwest::Url::parse(&format!("{}/{path}", self.api_root))
            .map_err(|_| "TMDB 地址".to_owned())?;
        {
            let mut query = url.query_pairs_mut();
            query.append_pair("api_key", &self.api_key);
            query.append_pair("language", &self.language);
            query.append_pair("query", title);
            query.append_pair("include_adult", "false");
            if let Some(year) = year {
                query.append_pair(
                    if is_tv { "first_air_date_year" } else { "year" },
                    &year.to_string(),
                );
            }
        }
        if let Some(metrics) = &self.metrics {
            metrics.scrape_search_request();
        }
        let body = self.get(&url)?;
        let parsed: SearchResponse =
            serde_json::from_slice(&body).map_err(|_| "TMDB 返回格式不正确".to_owned())?;
        Ok(parsed.results)
    }

    fn get(&self, url: &reqwest::Url) -> Result<Vec<u8>, String> {
        self.limiter.acquire()?;
        let response = self.http.get(url.clone()).send().map_err(|error| {
            // 不把 URL 带进错误：查询串里有 api_key。
            if error.is_timeout() {
                let error = TmdbHttpError::timeout();
                if let Some(metrics) = &self.metrics {
                    metrics.scrape_timeout();
                }
                error.message("TMDB 请求超时")
            } else {
                "TMDB 请求失败".to_owned()
            }
        })?;
        let status = response.status().as_u16();
        let retry_after = Self::retry_after(&response);
        self.limiter.on_response(status, retry_after);
        self.record_status(status);
        if !response.status().is_success() {
            let error = TmdbHttpError::status(status, retry_after);
            return Err(error.message("TMDB 返回"));
        }
        read_limited(response, MAX_API_BYTES)
    }

    fn download_poster(&self, path: &str) -> Result<Option<(Vec<u8>, &'static str)>, String> {
        self.download_image(path, "w500")
    }

    fn download_image(
        &self,
        path: &str,
        size: &str,
    ) -> Result<Option<(Vec<u8>, &'static str)>, String> {
        if !catalog::safe_image(path, size) {
            return Err("TMDB 图片路径或规格无效".into());
        }
        let url = reqwest::Url::parse(&format!("{}/{size}{path}", self.image_root))
            .map_err(|_| "TMDB 图片地址".to_owned())?;
        if let Some(metrics) = &self.metrics {
            metrics.scrape_image_request();
        }
        self.limiter.acquire()?;
        let response = self
            .http
            .get(url)
            .send()
            .map_err(|error| {
                if error.is_timeout() {
                    if let Some(metrics) = &self.metrics {
                        metrics.scrape_timeout();
                    }
                }
                "TMDB 海报下载失败".to_owned()
            })?;
        let status = response.status().as_u16();
        let retry_after = Self::retry_after(&response);
        self.limiter.on_response(status, retry_after);
        self.record_status(status);
        if !response.status().is_success() {
            if matches!(status, 401 | 403 | 429) {
                let error = TmdbHttpError::status(status, retry_after);
                return Err(error.message("TMDB 返回"));
            }
            return Ok(None);
        }
        let ext = match response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .unwrap_or("")
        {
            "image/png" => "png",
            "image/webp" => "webp",
            _ => "jpg",
        };
        let bytes = read_limited(response, MAX_POSTER_BYTES as usize)?;
        if !bytes.starts_with(&[0xff, 0xd8, 0xff])
            && !bytes.starts_with(b"\x89PNG\r\n\x1a\n")
            && !(bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP"))
        {
            return Err("TMDB 图片格式无效".into());
        }
        Ok(Some((bytes, ext)))
    }
}

fn read_limited<R: Read>(reader: R, limit: usize) -> Result<Vec<u8>, String> {
    let mut buf = Vec::new();
    reader
        .take(limit as u64 + 1)
        .read_to_end(&mut buf)
        .map_err(|_| "TMDB 响应读取失败".to_owned())?;
    if buf.len() > limit {
        return Err("TMDB 响应过大".to_owned());
    }
    Ok(buf)
}

#[derive(Deserialize)]
struct SearchResponse {
    #[serde(default)]
    results: Vec<SearchItem>,
}

#[derive(Deserialize)]
struct SearchItem {
    id: i64,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    original_title: Option<String>,
    #[serde(default)]
    original_name: Option<String>,
    #[serde(default)]
    overview: Option<String>,
    #[serde(default)]
    release_date: Option<String>,
    #[serde(default)]
    first_air_date: Option<String>,
    #[serde(default)]
    vote_average: Option<f64>,
    #[serde(default)]
    poster_path: Option<String>,
}

fn pick(items: Vec<SearchItem>, title: &str, year: Option<i32>, is_tv: bool) -> Option<Match> {
    let wanted = normalize_key(title);
    let mut best: Option<(i32, Match)> = None;
    for item in items {
        let name = if is_tv {
            item.name.or(item.title)
        } else {
            item.title.or(item.name)
        }
        .unwrap_or_default();
        if name.trim().is_empty() {
            continue;
        }
        let original = if is_tv {
            item.original_name.or(item.original_title)
        } else {
            item.original_title.or(item.original_name)
        };
        let date = if is_tv {
            item.first_air_date.or(item.release_date)
        } else {
            item.release_date.or(item.first_air_date)
        };
        let found_year = date
            .as_deref()
            .and_then(|date| date.get(..4))
            .and_then(|year| year.parse::<i32>().ok());
        let mut score = 0;
        if normalize_key(&name) == wanted {
            score += 10;
        } else if normalize_key(&name).contains(&wanted) || wanted.contains(&normalize_key(&name)) {
            score += 5;
        }
        if let (Some(wanted_year), Some(found_year)) = (year, found_year) {
            if wanted_year == found_year {
                score += 6;
            } else if (wanted_year - found_year).abs() <= 1 {
                score += 2;
            } else {
                score -= 4;
            }
        }
        let matched = Match {
            id: item.id,
            title: name,
            original_title: original,
            overview: item.overview.filter(|text| !text.trim().is_empty()),
            year: found_year,
            rating: item.vote_average.filter(|rating| *rating > 0.0),
            poster_path: item.poster_path,
        };
        if best
            .as_ref()
            .is_none_or(|(best_score, _)| score > *best_score)
        {
            best = Some((score, matched));
        }
    }
    // 完全不像的结果不要硬贴（避免把「未知文件」配到热门片上）。
    best.filter(|(score, _)| *score >= 5)
        .map(|(_, found)| found)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_exact_title_and_year() {
        let items: Vec<SearchItem> = serde_json::from_value(serde_json::json!([
            {"id": 1, "title": "Dune", "release_date": "1984-12-14", "vote_average": 6.5},
            {"id": 2, "title": "Dune", "release_date": "2021-10-22", "vote_average": 8.1, "poster_path": "/x.jpg"},
            {"id": 3, "title": "Dune: Part Two", "release_date": "2024-02-27", "vote_average": 8.2}
        ]))
        .unwrap();
        let found = pick(items, "Dune", Some(2021), false).unwrap();
        assert_eq!(found.id, 2);
        assert_eq!(found.year, Some(2021));
        assert_eq!(found.poster_path.as_deref(), Some("/x.jpg"));
    }

    #[test]
    fn rejects_unrelated_results() {
        let items: Vec<SearchItem> = serde_json::from_value(serde_json::json!([
            {"id": 9, "title": "Something Else", "release_date": "2020-01-01"}
        ]))
        .unwrap();
        assert!(pick(items, "Dune", Some(2021), false).is_none());
    }

    #[test]
    fn maps_tv_fields() {
        let items: Vec<SearchItem> = serde_json::from_value(serde_json::json!([
            {"id": 7, "name": "三体", "original_name": "Three-Body", "first_air_date": "2023-01-15", "vote_average": 8.0}
        ]))
        .unwrap();
        let found = pick(items, "三体", Some(2023), true).unwrap();
        assert_eq!(found.id, 7);
        assert_eq!(found.original_title.as_deref(), Some("Three-Body"));
        assert_eq!(found.year, Some(2023));
    }

    #[test]
    fn limiter_ramps_and_cools_down_after_429() {
        let limiter = TmdbLimiter::with_rate(TMDB_RATE_START, TMDB_RATE_MAX);
        assert_eq!(limiter.rate_per_sec(), 20.0);
        for _ in 0..TMDB_RATE_RAMP_SUCCESSES {
            limiter.on_response(200, None);
        }
        assert_eq!(limiter.rate_per_sec(), 25.0);
        for _ in 0..TMDB_RATE_RAMP_SUCCESSES {
            limiter.on_response(200, None);
        }
        assert_eq!(limiter.rate_per_sec(), 30.0);
        limiter.on_response(429, Some(Duration::from_secs(2)));
        assert_eq!(limiter.rate_per_sec(), 15.0);
        assert!(limiter.cooldown_remaining() > Duration::ZERO);
        let error = limiter.acquire().unwrap_err();
        assert!(error.contains("429"));
        let parsed = TmdbHttpError::status(429, Some(Duration::from_secs(2)));
        assert!(parsed.retryable);
        assert!(parsed.message("TMDB 返回").contains("2 秒后可重试"));
    }

    #[test]
    fn counts_requests_cache_hits_and_http_errors() {
        use crate::cloud::test_http::{MockServer, Reply};
        use crate::metrics::TaskMetrics;
        use std::sync::Arc;

        let dir = tempfile::tempdir().unwrap();
        let cache = TmdbCache::open(dir.path());
        let metrics = Arc::new(TaskMetrics::default());
        let server = MockServer::start(vec![
            Reply::text(429, "slow down"),
            Reply::text(401, "unauthorized"),
        ]);
        let client = TmdbClient::new("synthetic-key", "zh-CN", "")
            .with_metrics(metrics.clone())
            .with_endpoints(
                &format!("{}/3", server.base()),
                &format!("{}/t/p", server.base()),
            );
        assert!(client
            .candidates_cached(&cache, "movie", "x", None, false)
            .is_err());
        assert!(client.cooldown_remaining() > Duration::ZERO);
        // 冷却期间请求不重试；显式清掉冷却后再验证 401 计数。
        client.limiter.reset_rate_test();
        assert!(client.details_cached(&cache, "movie", 1, false).is_err());
        let snapshot = metrics.snapshot();
        assert_eq!(snapshot["catalog.scrape.search_requests"], 1);
        assert_eq!(snapshot["catalog.scrape.details_requests"], 1);
        assert_eq!(snapshot["catalog.scrape.rate_limited"], 1);
        assert_eq!(snapshot["catalog.scrape.auth_failed"], 1);
    }
}
