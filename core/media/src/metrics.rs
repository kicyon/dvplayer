//! 内部性能计数：只记录聚合数字和耗时，不记录文件名、URL 或凭据。
//!
//! 计数器只在任务内使用，通过 [`TaskMetrics::snapshot`] 输出稳定键名；
//! 网络请求在发出前计数，失败也会保留诊断分类。

use serde_json::{json, Value};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::Duration;

/// 延迟样本上限；超出后仍累计总数和次数，百分位按已采集样本估算。
const LATENCY_SAMPLE_CAP: usize = 65_536;

#[derive(Default)]
struct LatencyState {
    samples_us: Vec<u32>,
    count: u64,
    total_us: u64,
    max_us: u64,
}

#[derive(Default)]
struct Latency {
    state: Mutex<LatencyState>,
}

struct LatencySummary {
    total_ms: f64,
    avg_ms: f64,
    p50_ms: f64,
    p95_ms: f64,
    max_ms: f64,
}

impl Latency {
    fn observe(&self, elapsed: Duration) {
        let micros = u64::try_from(elapsed.as_micros()).unwrap_or(u64::MAX);
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.count = state.count.saturating_add(1);
        state.total_us = state.total_us.saturating_add(micros);
        state.max_us = state.max_us.max(micros);
        if state.samples_us.len() < LATENCY_SAMPLE_CAP {
            state.samples_us.push(micros.min(u32::MAX as u64) as u32);
        }
    }

    fn summary(&self) -> LatencySummary {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let percentile = |samples: &mut [u32], p: f64| -> f64 {
            if samples.is_empty() {
                0.0
            } else {
                let index = ((samples.len() - 1) as f64 * p).round() as usize;
                let (_, value, _) = samples.select_nth_unstable(index);
                *value as f64 / 1000.0
            }
        };
        let p50_ms = percentile(&mut state.samples_us, 0.5);
        let p95_ms = percentile(&mut state.samples_us, 0.95);
        LatencySummary {
            total_ms: state.total_us as f64 / 1000.0,
            avg_ms: if state.count == 0 {
                0.0
            } else {
                state.total_us as f64 / state.count as f64 / 1000.0
            },
            p50_ms,
            p95_ms,
            max_ms: state.max_us as f64 / 1000.0,
        }
    }
}

#[derive(Default)]
pub(crate) struct TaskMetrics {
    scan_pages: AtomicU64,
    scan_page_items: AtomicU64,
    scan_page_limit_last: AtomicU64,
    scan_page_limit_max: AtomicU64,
    scan_page_errors: AtomicU64,
    scan_rate_limited: AtomicU64,
    scan_risk_control: AtomicU64,
    scan_timeouts: AtomicU64,
    scan_page_latency: Latency,
    scan_parse_latency: Latency,
    scan_directories: AtomicU64,
    scan_videos: AtomicU64,
    scan_sidecars: AtomicU64,
    scan_db_batches: AtomicU64,
    scan_db_batch_latency: Latency,

    scrape_items_seen: AtomicU64,
    scrape_items_skipped: AtomicU64,
    scrape_search_requests: AtomicU64,
    scrape_details_requests: AtomicU64,
    scrape_image_requests: AtomicU64,
    scrape_cache_hits: AtomicU64,
    scrape_rate_limited: AtomicU64,
    scrape_timeouts: AtomicU64,
    scrape_auth_failed: AtomicU64,
    scrape_identity_done: AtomicU64,
    scrape_artwork_done: AtomicU64,
    scrape_unique_search_keys: AtomicU64,
    scrape_unique_works: AtomicU64,
    scrape_identity_latency: Latency,
    scrape_artwork_latency: Latency,
    scrape_db_commits: AtomicU64,
    scrape_db_commit_latency: Latency,
}

impl TaskMetrics {
    fn add(counter: &AtomicU64, amount: u64) {
        if amount > 0 {
            counter.fetch_add(amount, Ordering::Relaxed);
        }
    }

    pub(crate) fn observe_scan_page(
        &self,
        items: Option<usize>,
        elapsed: Duration,
        error: Option<&str>,
    ) {
        Self::add(&self.scan_pages, 1);
        if let Some(items) = items {
            Self::add(&self.scan_page_items, items as u64);
        }
        self.scan_page_latency.observe(elapsed);
        if let Some(error) = error {
            Self::add(&self.scan_page_errors, 1);
            if error.starts_with("RATE_LIMITED") || error.contains("HTTP 429") {
                Self::add(&self.scan_rate_limited, 1);
            } else if error.starts_with("RISK_CONTROL") {
                Self::add(&self.scan_risk_control, 1);
            } else if error.starts_with("TIMEOUT") {
                Self::add(&self.scan_timeouts, 1);
            }
        }
    }

    pub(crate) fn observe_scan_parse(&self, elapsed: Duration) {
        self.scan_parse_latency.observe(elapsed);
    }

    pub(crate) fn observe_scan_page_limit(&self, limit: u32) {
        let limit = u64::from(limit);
        self.scan_page_limit_last.store(limit, Ordering::Relaxed);
        self.scan_page_limit_max.fetch_max(limit, Ordering::Relaxed);
    }

    pub(crate) fn add_scan_directories(&self, amount: usize) {
        Self::add(&self.scan_directories, amount as u64);
    }

    pub(crate) fn add_scan_videos(&self, amount: usize) {
        Self::add(&self.scan_videos, amount as u64);
    }

    pub(crate) fn add_scan_sidecars(&self, amount: usize) {
        Self::add(&self.scan_sidecars, amount as u64);
    }

    pub(crate) fn observe_scan_db_batch(&self, elapsed: Duration) {
        Self::add(&self.scan_db_batches, 1);
        self.scan_db_batch_latency.observe(elapsed);
    }

    pub(crate) fn scrape_item_seen(&self) {
        Self::add(&self.scrape_items_seen, 1);
    }

    pub(crate) fn scrape_item_skipped(&self) {
        Self::add(&self.scrape_items_skipped, 1);
    }

    pub(crate) fn scrape_search_request(&self) {
        Self::add(&self.scrape_search_requests, 1);
    }

    /// 详情、海报列表和分集元数据都属于作品资料请求；图片下载另计。
    pub(crate) fn scrape_details_request(&self) {
        Self::add(&self.scrape_details_requests, 1);
    }

    pub(crate) fn scrape_image_request(&self) {
        Self::add(&self.scrape_image_requests, 1);
    }

    /// 任务内内存缓存与 `TmdbCache` 持久缓存的有效命中都计入这里。
    pub(crate) fn scrape_cache_hit(&self) {
        Self::add(&self.scrape_cache_hits, 1);
    }

    pub(crate) fn scrape_rate_limited(&self) {
        Self::add(&self.scrape_rate_limited, 1);
    }

    pub(crate) fn scrape_timeout(&self) {
        Self::add(&self.scrape_timeouts, 1);
    }

    pub(crate) fn scrape_auth_failed(&self) {
        Self::add(&self.scrape_auth_failed, 1);
    }

    pub(crate) fn scrape_identity_done(&self) {
        Self::add(&self.scrape_identity_done, 1);
    }

    pub(crate) fn scrape_artwork_done(&self) {
        Self::add(&self.scrape_artwork_done, 1);
    }

    pub(crate) fn scrape_unique_search_key(&self) {
        Self::add(&self.scrape_unique_search_keys, 1);
    }

    pub(crate) fn scrape_unique_work(&self) {
        Self::add(&self.scrape_unique_works, 1);
    }

    pub(crate) fn observe_scrape_identity(&self, elapsed: Duration) {
        self.scrape_identity_latency.observe(elapsed);
    }

    pub(crate) fn observe_scrape_artwork(&self, elapsed: Duration) {
        self.scrape_artwork_latency.observe(elapsed);
    }

    pub(crate) fn observe_scrape_db_commit(&self, elapsed: Duration) {
        Self::add(&self.scrape_db_commits, 1);
        self.scrape_db_commit_latency.observe(elapsed);
    }

    /// 对外/测试报告的稳定聚合结构；只含数字，不含文件名、URL、凭据。
    pub(crate) fn snapshot(&self) -> Value {
        let page = self.scan_page_latency.summary();
        let parse = self.scan_parse_latency.summary();
        let scan_batch = self.scan_db_batch_latency.summary();
        let scrape_commit = self.scrape_db_commit_latency.summary();
        let identity = self.scrape_identity_latency.summary();
        let artwork = self.scrape_artwork_latency.summary();
        let load = |counter: &AtomicU64| counter.load(Ordering::Relaxed);
        let mut snapshot = json!({
            "catalog.scan.pages": load(&self.scan_pages),
            "catalog.scan.page_items": load(&self.scan_page_items),
            "catalog.scan.page_limit_last": load(&self.scan_page_limit_last),
            "catalog.scan.page_limit_max": load(&self.scan_page_limit_max),
            "catalog.scan.page_latency_ms": page.total_ms,
            "catalog.scan.page_latency_avg_ms": page.avg_ms,
            "catalog.scan.page_latency_p50_ms": page.p50_ms,
            "catalog.scan.page_latency_p95_ms": page.p95_ms,
            "catalog.scan.page_latency_max_ms": page.max_ms,
            "catalog.scan.page_errors": load(&self.scan_page_errors),
            "catalog.scan.rate_limited": load(&self.scan_rate_limited),
            "catalog.scan.risk_control": load(&self.scan_risk_control),
            "catalog.scan.timeouts": load(&self.scan_timeouts),
            "catalog.scan.parse_latency_ms": parse.total_ms,
            "catalog.scan.directories": load(&self.scan_directories),
            "catalog.scan.videos": load(&self.scan_videos),
            "catalog.scan.sidecars": load(&self.scan_sidecars),
            "catalog.scan.db_batches": load(&self.scan_db_batches),
            "catalog.scan.db_batch_latency_ms": scan_batch.total_ms,
            "catalog.scan.db_batch_latency_avg_ms": scan_batch.avg_ms,
            "catalog.scan.db_batch_latency_p50_ms": scan_batch.p50_ms,
            "catalog.scan.db_batch_latency_p95_ms": scan_batch.p95_ms,
            "catalog.scan.db_batch_latency_max_ms": scan_batch.max_ms,
            "catalog.scrape.items_seen": load(&self.scrape_items_seen),
            "catalog.scrape.items_skipped": load(&self.scrape_items_skipped),
            "catalog.scrape.search_requests": load(&self.scrape_search_requests),
            "catalog.scrape.details_requests": load(&self.scrape_details_requests),
            "catalog.scrape.image_requests": load(&self.scrape_image_requests),
            "catalog.scrape.cache_hits": load(&self.scrape_cache_hits),
            "catalog.scrape.rate_limited": load(&self.scrape_rate_limited),
            "catalog.scrape.timeouts": load(&self.scrape_timeouts),
            "catalog.scrape.auth_failed": load(&self.scrape_auth_failed),
            "catalog.scrape.identity_done": load(&self.scrape_identity_done),
            "catalog.scrape.artwork_done": load(&self.scrape_artwork_done),
            "catalog.scrape.db_commits": load(&self.scrape_db_commits),
            "catalog.scrape.db_commit_latency_ms": scrape_commit.total_ms,
            "catalog.scrape.db_commit_latency_avg_ms": scrape_commit.avg_ms,
            "catalog.scrape.db_commit_latency_p50_ms": scrape_commit.p50_ms,
            "catalog.scrape.db_commit_latency_p95_ms": scrape_commit.p95_ms,
            "catalog.scrape.db_commit_latency_max_ms": scrape_commit.max_ms,
        });
        if let Some(map) = snapshot.as_object_mut() {
            map.insert(
                "catalog.scrape.unique_search_keys".into(),
                json!(load(&self.scrape_unique_search_keys)),
            );
            map.insert(
                "catalog.scrape.unique_works".into(),
                json!(load(&self.scrape_unique_works)),
            );
            map.insert(
                "catalog.scrape.identity_latency_ms".into(),
                json!(identity.total_ms),
            );
            map.insert(
                "catalog.scrape.identity_latency_avg_ms".into(),
                json!(identity.avg_ms),
            );
            map.insert(
                "catalog.scrape.identity_latency_p50_ms".into(),
                json!(identity.p50_ms),
            );
            map.insert(
                "catalog.scrape.identity_latency_p95_ms".into(),
                json!(identity.p95_ms),
            );
            map.insert(
                "catalog.scrape.identity_latency_max_ms".into(),
                json!(identity.max_ms),
            );
            map.insert(
                "catalog.scrape.artwork_latency_ms".into(),
                json!(artwork.total_ms),
            );
            map.insert(
                "catalog.scrape.artwork_latency_avg_ms".into(),
                json!(artwork.avg_ms),
            );
            map.insert(
                "catalog.scrape.artwork_latency_p50_ms".into(),
                json!(artwork.p50_ms),
            );
            map.insert(
                "catalog.scrape.artwork_latency_p95_ms".into(),
                json!(artwork.p95_ms),
            );
            map.insert(
                "catalog.scrape.artwork_latency_max_ms".into(),
                json!(artwork.max_ms),
            );
        }
        snapshot
    }
}
