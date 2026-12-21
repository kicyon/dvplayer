//! P0 性能基线：固定合成数据集 + 内部计数快照。
//!
//! 基准测试默认忽略，需要显式运行并查看输出：
//! `cargo test -p dvplayer-media --lib catalog::perf -- --ignored --nocapture`
//!
//! 115 扫描基准用内存中的固定分页模拟 115 返回（不走真实账号）；TMDB 基准使用
//! 本地 mock HTTP，并给每个请求固定 1ms 延迟模拟网络往返。输出只含计数、耗时和
//! 固定合成名字，不含真实凭据或文件名。

use super::*;
use crate::cloud::test_http::{MockServer, Reply, Request as MockRequest};
use crate::scrape::tmdb::TmdbClient;
use serde_json::json;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};

const SCAN_DIRECTORIES: usize = 100;
const SCAN_VIDEOS_PER_DIRECTORY: usize = 100;
const SCAN_SIDECARS_PER_DIRECTORY: usize = 20;
/// 与 `CloudScanSession` 的 115 页大小上限一致。
const SCAN_MAX_PAGE_LIMIT: u32 = 1150;
const MATRIX_DIRECTORIES: usize = 4;
const MATRIX_VIDEOS_PER_DIRECTORY: usize = 2300;

const SCRAPE_MOVIE_TITLES: usize = 600;
const SCRAPE_MOVIE_COPIES: usize = 2;
const SCRAPE_TV_SERIES: usize = 50;
const SCRAPE_TV_EPISODES: usize = 2;
const MOCK_TMDB_DELAY: Duration = Duration::from_millis(1);
const MOCK_JPEG: &[u8] = b"\xff\xd8\xff\xe0synthetic-tmdb-image";

fn node(source: &str, raw: &str, name: &str, kind: &str) -> Node {
    Node {
        source: source.into(),
        raw: raw.into(),
        name: name.into(),
        kind: kind.into(),
        item_id: format!("{source}:{kind}:{raw}:{name}"),
        size: if kind == "folder" { 0 } else { 1 },
        modified: 1,
        thumb: String::new(),
    }
}

fn root_node() -> Node {
    node("drive", "0", "影视库", "folder")
}

fn create_library(db: &mut Connection, root: &Node) -> i64 {
    store::command(db, &json!({"op":"create","name":"合成性能库","roots":[root]}))
        .unwrap()["id"]
        .as_i64()
        .unwrap()
}

/// 把 `pages` 当作 115 分页输出：按 `cursor` 偏移切片，页大小固定。
fn paged_scan(
    db: &mut Connection,
    id: i64,
    pages: &HashMap<String, Arc<Vec<Node>>>,
    page_limit: usize,
    job: &scan::Job,
) -> Res<()> {
    let plan = store::plan(db, id)?;
    let metrics = job.metrics();
    scan::walk(db, job, id, plan, None, |parent, cursor| {
        metrics.observe_scan_page_limit(page_limit as u32);
        let list = pages
            .get(&parent.raw)
            .cloned()
            .unwrap_or_else(|| Arc::new(Vec::new()));
        let start = cursor as usize;
        let end = start.saturating_add(page_limit).min(list.len());
        let next = (end < list.len()).then_some(end as u64);
        Ok(Page {
            nodes: list[start..end].to_vec(),
            next,
        })
    })
}

fn adaptive_scan(
    db: &mut Connection,
    id: i64,
    pages: &HashMap<String, Arc<Vec<Node>>>,
    max_limit: u32,
    job: &scan::Job,
) -> Res<()> {
    let plan = store::plan(db, id)?;
    let metrics = job.metrics();
    let adaptive = std::sync::Mutex::new(scan::AdaptivePageSize::new(max_limit));
    scan::walk(db, job, id, plan, None, |parent, cursor| {
        let limit = adaptive
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .limit();
        metrics.observe_scan_page_limit(limit);
        let started = Instant::now();
        let list = pages
            .get(&parent.raw)
            .cloned()
            .unwrap_or_else(|| Arc::new(Vec::new()));
        let start = cursor as usize;
        let end = start
            .saturating_add(limit as usize)
            .min(list.len());
        let next = (end < list.len()).then_some(end as u64);
        let nodes = list[start..end].to_vec();
        let count = nodes.len();
        let result = Ok(Page { nodes, next });
        adaptive
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .on_success(count, next.is_some(), started.elapsed(), Instant::now());
        result
    })
}

fn scan_with_workers(
    db: &mut Connection,
    id: i64,
    pages: &HashMap<String, Arc<Vec<Node>>>,
    page_limit: usize,
    workers: usize,
    delay: Duration,
    job: &scan::Job,
) -> Res<()> {
    let plan = store::plan(db, id)?;
    let metrics = job.metrics();
    scan::walk_with_workers(db, job, id, plan, None, workers, |parent, cursor| {
        std::thread::sleep(delay);
        let limit = page_limit as u32;
        metrics.observe_scan_page_limit(limit);
        let list = pages
            .get(&parent.raw)
            .cloned()
            .unwrap_or_else(|| Arc::new(Vec::new()));
        let start = cursor as usize;
        let end = start.saturating_add(limit as usize).min(list.len());
        let next = (end < list.len()).then_some(end as u64);
        Ok(Page {
            nodes: list[start..end].to_vec(),
            next,
        })
    })
}

fn page_size_matrix_tree() -> HashMap<String, Arc<Vec<Node>>> {
    let mut pages = HashMap::new();
    let mut root_children = Vec::new();
    for directory in 0..MATRIX_DIRECTORIES {
        let raw = format!("matrix-dir-{directory}");
        let name = format!("矩阵目录 {directory}");
        root_children.push(node("drive", &raw, &name, "folder"));
        let entries = (0..MATRIX_VIDEOS_PER_DIRECTORY)
            .map(|video| {
                let file_name = format!("矩阵电影 {video:04} (2020).mkv");
                node(
                    "drive",
                    &format!("matrix-v-{directory}-{video:04}"),
                    &file_name,
                    "video",
                )
            })
            .collect();
        pages.insert(raw, Arc::new(entries));
    }
    pages.insert("0".into(), Arc::new(root_children));
    pages
}

fn scan_synthetic_tree() -> HashMap<String, Arc<Vec<Node>>> {
    let mut pages = HashMap::new();
    let mut root_children = Vec::new();
    for directory in 0..SCAN_DIRECTORIES {
        let raw = format!("dir-{directory:03}");
        let name = format!("目录 {directory:03}");
        root_children.push(node("drive", &raw, &name, "folder"));
        let mut entries = Vec::with_capacity(SCAN_VIDEOS_PER_DIRECTORY + SCAN_SIDECARS_PER_DIRECTORY);
        // 视频名跨目录重复，便于同时观察标题/年份规则和重复作品。
        for video in 0..SCAN_VIDEOS_PER_DIRECTORY {
            let file_name = format!("合成电影 {video:03} (2020) 1080p.mkv");
            let raw = format!("v-{directory:03}-{video:03}");
            entries.push(node("drive", &raw, &file_name, "video"));
        }
        for sidecar in 0..SCAN_SIDECARS_PER_DIRECTORY {
            let raw = format!("s-{directory:03}-{sidecar:02}");
            if sidecar < 10 {
                let name = format!("合成电影 {sidecar:03}.nfo");
                entries.push(node("drive", &raw, &name, "nfo"));
            } else {
                let name = format!("poster-{sidecar:02}.jpg");
                entries.push(node("drive", &raw, &name, "image"));
            }
        }
        pages.insert(raw, Arc::new(entries));
    }
    pages.insert("0".into(), Arc::new(root_children));
    pages
}

#[test]
#[ignore = "合成性能基线：显式运行 --ignored --nocapture"]
fn synthetic_scan_baseline() {
    let dir = tempfile::tempdir().unwrap();
    let mut db = open(dir.path().to_str().unwrap()).unwrap();
    let root = root_node();
    let id = create_library(&mut db, &root);
    let pages = scan_synthetic_tree();
    for run in 1..=2 {
        let job = scan::Job::default();
        let started = Instant::now();
        adaptive_scan(&mut db, id, &pages, SCAN_MAX_PAGE_LIMIT, &job).unwrap();
        let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
        let metrics = job.metrics().snapshot();
        println!(
            "{}",
            json!({
                "scenario": format!("115_scan_synthetic_run_{run}"),
                "dataset": {
                    "directories": SCAN_DIRECTORIES + 1,
                    "videos": SCAN_DIRECTORIES * SCAN_VIDEOS_PER_DIRECTORY,
                    "sidecars": SCAN_DIRECTORIES * SCAN_SIDECARS_PER_DIRECTORY,
                    "page_limit": metrics["catalog.scan.page_limit_max"],
                    "initial_page_limit": 500,
                },
                "elapsed_ms": elapsed_ms,
                "metrics": metrics,
            })
        );
        assert_eq!(metrics["catalog.scan.videos"], (SCAN_DIRECTORIES * SCAN_VIDEOS_PER_DIRECTORY) as u64);
        assert_eq!(metrics["catalog.scan.sidecars"], (SCAN_DIRECTORIES * SCAN_SIDECARS_PER_DIRECTORY) as u64);
    }
}

fn mock_tmdb(
    movies: HashMap<String, (i64, i32)>,
    series: HashMap<String, i64>,
) -> MockServer {
    let movie_titles: HashMap<i64, (String, i32)> = movies
        .iter()
        .map(|(title, (id, year))| (*id, (title.clone(), *year)))
        .collect();
    let series_titles: HashMap<i64, String> = series
        .iter()
        .map(|(title, id)| (*id, title.clone()))
        .collect();
    MockServer::start_handler(move |request: &MockRequest| {
        let Ok(url) = reqwest::Url::parse(&format!("http://mock{}", request.path)) else {
            return Reply::text(400, "bad url");
        };
        let path = url.path();
        let query: HashMap<String, String> = url
            .query_pairs()
            .map(|(key, value)| (key.into_owned(), value.into_owned()))
            .collect();
        let segments: Vec<&str> = path.split('/').filter(|part| !part.is_empty()).collect();
        let reply = match (segments.as_slice(), path) {
            (_, "/3/search/movie") => {
                let term = query.get("query").cloned().unwrap_or_default();
                let results = movies
                    .get(&term)
                    .map(|(id, year)| {
                        vec![json!({
                            "id": id,
                            "title": term,
                            "release_date": format!("{year}-01-01"),
                            "overview": "合成电影简介",
                            "vote_average": 7.5,
                            "poster_path": format!("/poster{id}.jpg")
                        })]
                    })
                    .unwrap_or_default();
                Reply::json(200, &json!({"results": results}).to_string())
            }
            (_, "/3/search/tv") => {
                let term = query.get("query").cloned().unwrap_or_default();
                let results = series
                    .get(&term)
                    .map(|id| {
                        vec![json!({
                            "id": id,
                            "name": term,
                            "original_name": format!("{term} Original"),
                            "first_air_date": "2021-05-01",
                            "overview": "合成剧集简介",
                            "vote_average": 8.0,
                            "poster_path": format!("/poster{id}.jpg")
                        })]
                    })
                    .unwrap_or_default();
                Reply::json(200, &json!({"results": results}).to_string())
            }
            (["3", "movie", id], _) => {
                let Ok(id) = id.parse::<i64>() else { return Reply::text(404, "no"); };
                let Some((title, year)) = movie_titles.get(&id) else { return Reply::text(404, "no"); };
                Reply::json(200, &json!({
                    "id": id,
                    "title": title,
                    "original_title": title,
                    "release_date": format!("{year}-01-01"),
                    "overview": "合成电影简介",
                    "vote_average": 7.5,
                    "poster_path": format!("/poster{id}.jpg"),
                    "backdrop_path": format!("/backdrop{id}.jpg"),
                    "original_language": "zh"
                }).to_string())
            }
            (["3", "tv", id], _) => {
                let Ok(id) = id.parse::<i64>() else { return Reply::text(404, "no"); };
                let Some(title) = series_titles.get(&id) else { return Reply::text(404, "no"); };
                Reply::json(200, &json!({
                    "id": id,
                    "name": title,
                    "original_name": format!("{title} Original"),
                    "first_air_date": "2021-05-01",
                    "overview": "合成剧集简介",
                    "vote_average": 8.0,
                    "poster_path": format!("/poster{id}.jpg"),
                    "backdrop_path": format!("/backdrop{id}.jpg"),
                    "original_language": "zh"
                }).to_string())
            }
            (["3", kind, id, "images"], _) => {
                let Ok(id) = id.parse::<i64>() else { return Reply::text(404, "no"); };
                if *kind != "movie" && *kind != "tv" {
                    return Reply::text(404, "no");
                }
                Reply::json(200, &json!({
                    "posters": [{
                        "file_path": format!("/poster{id}.jpg"),
                        "iso_639_1": "zh",
                        "width": 780,
                        "height": 1170,
                        "vote_average": 7.0
                    }]
                }).to_string())
            }
            (["3", "tv", id, "season", season, "episode", episode], _) => {
                let Ok(id) = id.parse::<i64>() else { return Reply::text(404, "no"); };
                if !series_titles.contains_key(&id) {
                    return Reply::text(404, "no");
                }
                Reply::json(200, &json!({
                    "still_path": format!("/still{id}_{season}_{episode}.jpg"),
                    "name": format!("第{episode}集")
                }).to_string())
            }
            (["t", "p", _size, _file], _) => Reply::bytes(200, "image/jpeg", MOCK_JPEG),
            _ => Reply::text(404, "not found"),
        };
        reply.delayed(MOCK_TMDB_DELAY)
    })
}

fn scrape_dataset(root: &Node) -> (Vec<Node>, HashMap<String, (i64, i32)>, HashMap<String, i64>) {
    let mut nodes = Vec::new();
    let mut movies = HashMap::new();
    let mut series = HashMap::new();
    // 两轮相同的标题/年份：第二轮会越过批次内 512 搜索键和 256 作品的缓存上限。
    for copy in 0..SCRAPE_MOVIE_COPIES {
        for index in 0..SCRAPE_MOVIE_TITLES {
            let name = format!("合成电影 {index:04} (2020).mkv");
            let node = node("drive", &format!("movie-{index:04}-{copy}"), &name, "video");
            if copy == 0 {
                let hint = metadata::classify(&node, root, None, "auto");
                movies.insert(hint.title, (10_000 + index as i64, hint.year.unwrap_or(2020)));
            }
            nodes.push(node);
        }
    }
    for index in 0..SCRAPE_TV_SERIES {
        for episode in 1..=SCRAPE_TV_EPISODES {
            let name = format!("合成剧 {index:03}.S01E{episode:02}.mkv");
            let node = node(
                "drive",
                &format!("tv-{index:03}-{episode:02}"),
                &name,
                "video",
            );
            if episode == 1 {
                let hint = metadata::classify(&node, root, None, "auto");
                series.insert(hint.title, 20_000 + index as i64);
            }
            nodes.push(node);
        }
    }
    (nodes, movies, series)
}

#[test]
#[ignore = "合成性能基线：显式运行 --ignored --nocapture"]
fn synthetic_scan_page_size_matrix() {
    let pages = page_size_matrix_tree();
    for (scenario, fixed_limit) in [
        ("page_limit_500", Some(500u32)),
        ("page_limit_1000", Some(1000u32)),
        ("page_limit_1150", Some(1150u32)),
        ("page_limit_adaptive", None),
    ] {
        let dir = tempfile::tempdir().unwrap();
        let mut db = open(dir.path().to_str().unwrap()).unwrap();
        let root = root_node();
        let id = create_library(&mut db, &root);
        let job = scan::Job::default();
        let started = Instant::now();
        match fixed_limit {
            Some(limit) => paged_scan(&mut db, id, &pages, limit as usize, &job).unwrap(),
            None => adaptive_scan(&mut db, id, &pages, SCAN_MAX_PAGE_LIMIT, &job).unwrap(),
        }
        let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
        let metrics = job.metrics().snapshot();
        println!(
            "{}",
            json!({
                "scenario": scenario,
                "dataset": {
                    "directories": MATRIX_DIRECTORIES + 1,
                    "videos": MATRIX_DIRECTORIES * MATRIX_VIDEOS_PER_DIRECTORY,
                },
                "elapsed_ms": elapsed_ms,
                "metrics": {
                    "catalog.scan.pages": metrics["catalog.scan.pages"],
                    "catalog.scan.page_limit_last": metrics["catalog.scan.page_limit_last"],
                    "catalog.scan.page_limit_max": metrics["catalog.scan.page_limit_max"],
                    "catalog.scan.db_batches": metrics["catalog.scan.db_batches"],
                    "catalog.scan.db_batch_latency_ms": metrics["catalog.scan.db_batch_latency_ms"],
                    "catalog.scan.videos": metrics["catalog.scan.videos"],
                }
            })
        );
        assert_eq!(
            metrics["catalog.scan.videos"],
            (MATRIX_DIRECTORIES * MATRIX_VIDEOS_PER_DIRECTORY) as u64
        );
    }
}

#[test]
#[ignore = "合成性能基线：显式运行 --ignored --nocapture"]
fn synthetic_scan_concurrency_matrix() {
    let pages = scan_synthetic_tree();
    for workers in [1usize, 2] {
        let dir = tempfile::tempdir().unwrap();
        let mut db = open(dir.path().to_str().unwrap()).unwrap();
        let root = root_node();
        let id = create_library(&mut db, &root);
        let job = scan::Job::default();
        let started = Instant::now();
        scan_with_workers(
            &mut db,
            id,
            &pages,
            500,
            workers,
            Duration::from_millis(20),
            &job,
        )
        .unwrap();
        let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
        let metrics = job.metrics().snapshot();
        println!(
            "{}",
            json!({
                "scenario": format!("scan_workers_{workers}"),
                "dataset": {
                    "directories": SCAN_DIRECTORIES + 1,
                    "videos": SCAN_DIRECTORIES * SCAN_VIDEOS_PER_DIRECTORY,
                    "sidecars": SCAN_DIRECTORIES * SCAN_SIDECARS_PER_DIRECTORY,
                    "page_limit": 500,
                    "simulated_page_delay_ms": 20,
                },
                "elapsed_ms": elapsed_ms,
                "metrics": {
                    "catalog.scan.pages": metrics["catalog.scan.pages"],
                    "catalog.scan.page_latency_ms": metrics["catalog.scan.page_latency_ms"],
                    "catalog.scan.db_batches": metrics["catalog.scan.db_batches"],
                    "catalog.scan.db_batch_latency_ms": metrics["catalog.scan.db_batch_latency_ms"],
                    "catalog.scan.videos": metrics["catalog.scan.videos"],
                }
            })
        );
        assert_eq!(metrics["catalog.scan.pages"], 101);
        assert_eq!(metrics["catalog.scan.videos"], 10_000);
    }
}

#[test]
#[ignore = "合成性能基线：显式运行 --ignored --nocapture"]
fn synthetic_scrape_baseline() {
    let dir = tempfile::tempdir().unwrap();
    let dir_str = dir.path().to_str().unwrap().to_owned();
    let mut db = open(&dir_str).unwrap();
    let root = root_node();
    let id = create_library(&mut db, &root);
    let (nodes, movies, series) = scrape_dataset(&root);
    let item_count = nodes.len();
    let pages = HashMap::from([("0".to_owned(), Arc::new(nodes))]);
    paged_scan(&mut db, id, &pages, item_count.max(1), &scan::Job::default()).unwrap();

    let server = mock_tmdb(movies, series);
    let api_root = format!("{}/3", server.base());
    let image_root = format!("{}/t/p", server.base());
    let req: Request = serde_json::from_value(json!({
        "dir": dir_str,
        "sources": [],
        "query": {},
        "prefs": {}
    }))
    .unwrap();
    let prefs = json!({
        "language": "zh-CN",
        "read": "full",
        "nfo": false,
        "localPoster": false,
        "posterLanguage": "zh",
        "fallback": "en",
        "last": "any",
        "movieSize": "w342",
        "tvSize": "w342",
        "backdropSize": "w780",
        "stillSize": "w300"
    });
    let rev = store::plan(&db, id).unwrap().0;
    let make_client = || {
        TmdbClient::new("synthetic-test-key", "zh-CN", "")
            .with_endpoints(&api_root, &image_root)
    };

    let mut previous_requests = 0usize;
    for (name, mode) in [("tmdb_scrape_cold", scraping::Mode::Update), ("tmdb_scrape_hot", scraping::Mode::Update)] {
        let job = scan::Job::default();
        let before_requests = server.requests().len();
        let started = Instant::now();
        let message = scraping::run_with_client(
            &mut db,
            id,
            rev,
            &req,
            mode,
            None,
            &prefs,
            &job,
            Some(make_client()),
        )
        .unwrap();
        let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
        let metrics = job.metrics().snapshot();
        let requests_now = server.requests().len();
        let requests_this_run = requests_now.saturating_sub(before_requests);
        let counted_requests = metrics["catalog.scrape.search_requests"].as_u64().unwrap_or(0)
            + metrics["catalog.scrape.details_requests"].as_u64().unwrap_or(0)
            + metrics["catalog.scrape.image_requests"].as_u64().unwrap_or(0);
        println!(
            "{}",
            json!({
                "scenario": name,
                "dataset": {
                    "movies": SCRAPE_MOVIE_TITLES * SCRAPE_MOVIE_COPIES,
                    "tv_episodes": SCRAPE_TV_SERIES * SCRAPE_TV_EPISODES,
                    "items": item_count,
                    "mock_request_delay_ms": MOCK_TMDB_DELAY.as_millis(),
                },
                "message": message,
                "elapsed_ms": elapsed_ms,
                "server_requests": requests_this_run,
                "total_server_requests": requests_now,
                "metrics": metrics,
            })
        );
        assert_eq!(counted_requests, requests_this_run as u64);
        assert_eq!(metrics["catalog.scrape.items_seen"], item_count as u64);
        assert_eq!(metrics["catalog.scrape.identity_done"], item_count as u64);
        assert_eq!(metrics["catalog.scrape.artwork_done"], item_count as u64);
        assert_eq!(metrics["catalog.scrape.rate_limited"], 0);
        if previous_requests == 0 {
            assert!(requests_this_run > 0, "冷缓存应有真实请求");
        } else {
            assert_eq!(requests_this_run, 0, "热缓存重复刮削不应再请求 TMDB");
        }
        previous_requests = requests_now;
    }
}

#[test]
fn metrics_snapshot_exposes_p0_counters_without_private_text() {
    let job = scan::Job::default();
    let metrics = job.metrics();
    metrics.observe_scan_page(Some(3), Duration::from_millis(2), None);
    metrics.observe_scan_page_limit(500);
    metrics.observe_scan_page(None, Duration::from_millis(4), Some("RATE_LIMITED: synthetic"));
    metrics.add_scan_directories(1);
    metrics.add_scan_videos(3);
    metrics.add_scan_sidecars(1);
    metrics.observe_scan_db_batch(Duration::from_millis(1));
    metrics.scrape_item_seen();
    metrics.scrape_item_skipped();
    metrics.scrape_search_request();
    metrics.scrape_details_request();
    metrics.scrape_image_request();
    metrics.scrape_cache_hit();
    metrics.scrape_rate_limited();
    metrics.scrape_identity_done();
    metrics.scrape_artwork_done();
    metrics.observe_scrape_db_commit(Duration::from_millis(1));
    let snapshot = metrics.snapshot();
    let text = snapshot.to_string();
    for key in [
        "catalog.scan.pages",
        "catalog.scan.page_items",
        "catalog.scan.page_limit_last",
        "catalog.scan.page_limit_max",
        "catalog.scan.page_latency_ms",
        "catalog.scan.directories",
        "catalog.scan.videos",
        "catalog.scan.sidecars",
        "catalog.scan.db_batches",
        "catalog.scan.db_batch_latency_ms",
        "catalog.scrape.items_seen",
        "catalog.scrape.items_skipped",
        "catalog.scrape.search_requests",
        "catalog.scrape.details_requests",
        "catalog.scrape.image_requests",
        "catalog.scrape.cache_hits",
        "catalog.scrape.rate_limited",
        "catalog.scrape.identity_done",
        "catalog.scrape.artwork_done",
    ] {
        assert!(snapshot.get(key).is_some(), "missing {key}");
    }
    assert_eq!(snapshot["catalog.scan.pages"], 2);
    assert_eq!(snapshot["catalog.scan.page_items"], 3);
    assert_eq!(snapshot["catalog.scan.page_limit_last"], 500);
    assert_eq!(snapshot["catalog.scan.page_limit_max"], 500);
    assert_eq!(snapshot["catalog.scan.rate_limited"], 1);
    assert_eq!(snapshot["catalog.scrape.items_seen"], 1);
    assert_eq!(snapshot["catalog.scrape.items_skipped"], 1);
    assert!(!text.contains("synthetic") && !text.contains("synthetic-test-key"));
}
