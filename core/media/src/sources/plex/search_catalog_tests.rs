use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use serde_json::{json, Value};
use url::Url;

use super::{PlexSource, Routes};

#[derive(Clone, Debug)]
struct PageRequest {
    library: String,
    offset: usize,
    size: usize,
    kind: String,
    sort: String,
}

struct CatalogPms {
    base: String,
    requests: Arc<Mutex<Vec<PageRequest>>>,
    stop: Arc<AtomicBool>,
    worker: Option<thread::JoinHandle<()>>,
}

impl CatalogPms {
    fn start(libraries: &[(&str, &str)], mut reply: impl FnMut(&PageRequest) -> (u16, Value) + Send + 'static) -> Self {
        let directories: Vec<_> = libraries.iter().map(|(key, kind)| {
            json!({"key": key, "title": key, "type": kind})
        }).collect();
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let requests = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let (recorded, stopping) = (requests.clone(), stop.clone());
        let worker = thread::spawn(move || {
            while !stopping.load(Ordering::Relaxed) {
                let (mut stream, _) = match listener.accept() {
                    Ok(value) => value,
                    Err(_) => { thread::sleep(Duration::from_millis(1)); continue; }
                };
                // BSD/macOS accept() inherits O_NONBLOCK from the listening socket;
                // Linux does not. Blocking is required for the response write to
                // complete instead of leaving the client with IncompleteMessage.
                stream.set_nonblocking(false).unwrap();
                stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
                let mut reader = BufReader::new(&stream);
                let mut first = String::new();
                if reader.read_line(&mut first).is_err() { continue; }
                loop {
                    let mut line = String::new();
                    match reader.read_line(&mut line) {
                        Ok(0) | Err(_) => break,
                        Ok(_) if line == "\r\n" => break,
                        Ok(_) => {}
                    }
                }
                let target = first.split_ascii_whitespace().nth(1).unwrap_or("/");
                let url = Url::parse(&format!("http://fixture{target}")).unwrap();
                let (status, body) = match url.path() {
                    "/identity" | "/" => (200, json!({"MediaContainer": {"machineIdentifier": "catalog-fixture"}})),
                    "/library/sections" => (200, json!({"MediaContainer": {"Directory": directories}})),
                    path if path.starts_with("/library/sections/") && path.ends_with("/all") => {
                        let parameters: HashMap<_, _> = url.query_pairs().into_owned().collect();
                        let request = PageRequest {
                            library: path.split('/').nth(3).unwrap().to_owned(),
                            offset: parameters["X-Plex-Container-Start"].parse().unwrap(),
                            size: parameters["X-Plex-Container-Size"].parse().unwrap(),
                            kind: parameters["type"].clone(),
                            sort: parameters["sort"].clone(),
                        };
                        recorded.lock().unwrap().push(request.clone());
                        reply(&request)
                    }
                    _ => (404, json!({})),
                };
                let body = body.to_string();
                let _ = write!(stream, "HTTP/1.1 {status} Fixture\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
            }
        });
        Self { base, requests, stop, worker: Some(worker) }
    }

    fn source(&self) -> PlexSource {
        let routes = Routes::manual("catalog-source".into(), "TEST_CATALOG_TOKEN", &self.base, "").unwrap();
        PlexSource::new("catalog-source".into(), "Plex".into(), String::new(), Arc::new(routes))
    }

    fn recorded(&self) -> Vec<PageRequest> { self.requests.lock().unwrap().clone() }
}

impl Drop for CatalogPms {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(worker) = self.worker.take() { worker.join().unwrap(); }
    }
}

fn page(request: &PageRequest, count: usize, total: Option<usize>) -> Value {
    let items: Vec<_> = (request.offset..request.offset + count).map(|index| {
        json!({"ratingKey": format!("{}:{index}", request.library), "title": format!("Title {index}"), "type": "movie"})
    }).collect();
    let mut response = json!({"MediaContainer": {"offset": request.offset, "Metadata": items}});
    if let Some(total) = total { response["MediaContainer"]["totalSize"] = json!(total); }
    response
}

fn assert_invalid<T>(result: crate::Result<T>) {
    assert!(matches!(result.err().unwrap(), crate::MediaError::Provider { code: "PROVIDER_RESPONSE_INVALID", .. }));
}

#[test]
fn short_pages_with_total_advance_by_returned_rows() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let count = match request.offset { 0 => 2, 2 => 1, 3 => 2, _ => 0 };
        let mut body = page(request, count, Some(5));
        if request.offset == 3 {
            body["MediaContainer"]["Metadata"][1]["title"] = json!("爱笑会议室");
            body["MediaContainer"]["Metadata"][1]["titleSort"] = json!("AXCW");
        }
        (200, body)
    });
    let entries = pms.source().fetch_search_catalog().unwrap();
    assert_eq!(entries.len(), 5);
    assert_eq!(entries[4].title_norm, "爱笑会议室");
    assert_eq!(entries[4].sort_norm, "axcw");
    let requests = pms.recorded();
    assert_eq!(requests.iter().map(|r| r.offset).collect::<Vec<_>>(), [0, 2, 3]);
    assert!(requests.iter().all(|r| r.size <= 200 && r.size > 0 && r.kind == "1" && r.sort == "titleSort:asc"));
}

#[test]
fn short_pages_without_total_require_an_empty_page() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        (200, page(request, match request.offset { 0 => 2, 2 => 1, _ => 0 }, None))
    });
    assert_eq!(pms.source().fetch_search_catalog().unwrap().len(), 3);
    assert_eq!(pms.recorded().iter().map(|r| r.offset).collect::<Vec<_>>(), [0, 2, 3]);
}

#[test]
fn remembered_total_survives_omission_and_string_counts_are_supported() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let mut body = page(request, if request.offset == 0 { 1 } else { 2 }, None);
        body["MediaContainer"]["offset"] = json!(request.offset.to_string());
        if request.offset == 0 { body["MediaContainer"]["totalSize"] = json!("3"); }
        (200, body)
    });
    assert_eq!(pms.source().fetch_search_catalog().unwrap().len(), 3);
    assert_eq!(pms.recorded().len(), 2);
}

#[test]
fn empty_libraries_complete_with_or_without_a_zero_total() {
    for total in [None, Some(0)] {
        let pms = CatalogPms::start(&[("1", "movie")], move |request| (200, page(request, 0, total)));
        assert!(pms.source().fetch_search_catalog().unwrap().is_empty());
        assert_eq!(pms.recorded().len(), 1);
    }
}

#[test]
fn reported_offsets_are_validated_even_on_empty_pages() {
    for count in [0, 1] {
        for offset in [json!(1), json!(-1), json!(1.5), json!("invalid"), Value::Null] {
            let pms = CatalogPms::start(&[("1", "movie")], move |request| {
                let mut body = page(request, count, None);
                body["MediaContainer"]["offset"] = offset.clone();
                (200, body)
            });
            assert_invalid(pms.source().fetch_search_catalog());
            assert_eq!(pms.recorded().len(), 1);
        }
    }
}

#[test]
fn invalid_totals_and_totals_below_the_returned_end_fail() {
    for total in [json!(0), json!(-1), json!(1.5), json!("invalid"), Value::Null] {
        let pms = CatalogPms::start(&[("1", "movie")], move |request| {
            let mut body = page(request, 1, None);
            body["MediaContainer"]["totalSize"] = total.clone();
            (200, body)
        });
        assert_invalid(pms.source().fetch_search_catalog());
    }
}

#[test]
fn changing_totals_fail_in_both_directions() {
    for later_total in [2, 4] {
        let pms = CatalogPms::start(&[("1", "movie")], move |request| {
            (200, page(request, 1, Some(if request.offset == 0 { 3 } else { later_total })))
        });
        assert_invalid(pms.source().fetch_search_catalog());
        assert_eq!(pms.recorded().len(), 2);
    }
}

#[test]
fn premature_empty_pages_fail_including_when_total_is_omitted_later() {
    for first_empty in [false, true] {
        let pms = CatalogPms::start(&[("1", "movie")], move |request| {
            (200, page(request, usize::from(!first_empty && request.offset == 0), if request.offset == 0 { Some(2) } else { None }))
        });
        assert_invalid(pms.source().fetch_search_catalog());
        assert_eq!(pms.recorded().len(), if first_empty { 1 } else { 2 });
    }
}

#[test]
fn oversized_item_pages_are_rejected() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| (200, page(request, 201, Some(201))));
    assert_invalid(pms.source().fetch_search_catalog());
    assert_eq!(pms.recorded().len(), 1);
}

#[test]
fn repeated_item_pages_fail_even_if_metadata_and_order_change() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let mut body = page(request, 2, Some(4));
        if request.offset > 0 {
            body["MediaContainer"]["Metadata"][0]["ratingKey"] = json!("1:1");
            body["MediaContainer"]["Metadata"][1]["ratingKey"] = json!("1:0");
        }
        (200, body)
    });
    assert_invalid(pms.source().fetch_search_catalog());
    assert_eq!(pms.recorded().len(), 2);
}

#[test]
fn nonadjacent_repeated_pages_fail_without_a_total() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let mut body = page(request, 1, None);
        body["MediaContainer"]["Metadata"][0]["ratingKey"] = json!(format!("1:{}", request.offset % 2));
        (200, body)
    });
    assert_invalid(pms.source().fetch_search_catalog());
    assert_eq!(pms.recorded().len(), 3);
}

#[test]
fn catalog_replay_shorter_window_cannot_complete_a_partial_catalog() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let mut body = page(request, if request.offset == 0 { 2 } else { 1 }, Some(3));
        if request.offset > 0 {
            body["MediaContainer"]["Metadata"][0]["ratingKey"] = json!("1:0");
        }
        (200, body)
    });
    let source = pms.source();
    assert_invalid(source.local_search("title"));
    assert!(source.search_cache.lock().unwrap().is_none());
    assert_eq!(pms.recorded().len(), 2);
}

#[test]
fn catalog_duplicate_identity_in_one_page_keeps_the_mappable_row() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let mut body = page(request, 2, Some(2));
        body["MediaContainer"]["Metadata"][0].as_object_mut().unwrap().remove("title");
        body["MediaContainer"]["Metadata"][1]["ratingKey"] = json!("1:0");
        (200, body)
    });
    let entries = pms.source().fetch_search_catalog().unwrap();
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].item.id, "1:0");
}

#[test]
fn catalog_repeated_unmappable_rows_do_not_hide_new_items() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| {
        let mut body = page(request, 2, Some(4));
        body["MediaContainer"]["Metadata"][0] = json!({"invalid": "same row"});
        (200, body)
    });
    let entries = pms.source().fetch_search_catalog().unwrap();
    assert_eq!(entries.iter().map(|entry| entry.item.id.as_str()).collect::<Vec<_>>(), ["1:1", "1:3"]);
    assert_eq!(pms.recorded().len(), 2);
}

#[test]
fn failed_refresh_does_not_cache_partial_entries_and_can_retry() {
    let mut fail_once = true;
    let pms = CatalogPms::start(&[("1", "movie")], move |request| {
        let mut body = page(request, 1, Some(2));
        if request.offset == 1 && fail_once {
            body["MediaContainer"]["Metadata"][0]["ratingKey"] = json!("1:0");
            fail_once = false;
        }
        (200, body)
    });
    let source = pms.source();
    assert_invalid(source.local_search("title"));
    assert!(source.search_cache.lock().unwrap().is_none());
    assert_eq!(source.local_search("title").unwrap().len(), 2);
    assert_eq!(source.local_search("title").unwrap().len(), 2);
    assert_eq!(pms.recorded().iter().map(|r| r.offset).collect::<Vec<_>>(), [0, 1, 0, 1]);
}

/// M3 回归：缓存未命中时的全目录抓取必须在 `search_cache` 锁外进行。
/// 旧实现持锁抓取（逐页最多 ~200 个请求），并发搜索被串行阻塞到分钟级。
#[test]
fn search_cache_lock_is_not_held_while_the_catalog_is_fetched() {
    let (fetching_tx, fetching_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let pms = CatalogPms::start(&[("1", "movie")], move |request| {
        if request.offset == 0 {
            // 第一页「在路上」时通知主线程，然后扣住响应，让抓取停在半程。
            let _ = fetching_tx.send(());
            let _ = release_rx.recv();
        }
        (200, page(request, 0, Some(0)))
    });
    let source = std::sync::Arc::new(pms.source());
    let searching = {
        let source = source.clone();
        std::thread::spawn(move || source.local_search("title"))
    };
    fetching_rx.recv().unwrap();
    assert!(
        source.search_cache.try_lock().is_ok(),
        "抓取期间 search_cache 必须可加锁：网络 I/O 不能持锁"
    );
    let _ = release_tx.send(());
    searching.join().unwrap().unwrap();
    assert!(source.search_cache.lock().unwrap().is_some());
}

#[test]
fn item_identity_tracking_is_scoped_to_each_library() {
    let pms = CatalogPms::start(&[("1", "movie"), ("2", "show")], |request| {
        let mut body = page(request, 1, Some(1));
        body["MediaContainer"]["Metadata"][0]["ratingKey"] = json!("shared-id");
        (200, body)
    });
    assert_eq!(pms.source().fetch_search_catalog().unwrap().len(), 2);
    assert_eq!(pms.recorded().iter().map(|r| r.kind.clone()).collect::<Vec<_>>(), ["1", "2"]);
}

#[test]
fn row_budget_allows_exact_completion_across_libraries() {
    let pms = CatalogPms::start(&[("1", "movie"), ("2", "show")], |request| {
        (200, page(request, request.size.min(10_000 - request.offset), Some(10_000)))
    });
    assert_eq!(pms.source().fetch_search_catalog().unwrap().len(), 20_000);
    let requests = pms.recorded();
    assert_eq!(requests.len(), 100);
    assert!(requests.iter().all(|request| request.size <= 200));
}

#[test]
fn row_budget_is_global_counts_raw_rows_and_caps_the_last_request() {
    let pms = CatalogPms::start(&[("1", "movie"), ("2", "show")], |request| {
        let total = if request.library == "1" { 10_001 } else { 10_000 };
        let mut body = page(request, request.size.min(total - request.offset), Some(total));
        for item in body["MediaContainer"]["Metadata"].as_array_mut().unwrap() {
            item.as_object_mut().unwrap().remove("title");
        }
        (200, body)
    });
    assert!(pms.source().fetch_search_catalog().is_err());
    let requests = pms.recorded();
    assert_eq!(requests.len(), 101);
    assert_eq!(requests.last().unwrap().size, 199);
    assert_eq!(requests.last().unwrap().offset, 9_800);
}

#[test]
fn exhausting_row_budget_without_a_total_is_an_error() {
    let pms = CatalogPms::start(&[("1", "movie")], |request| (200, page(request, request.size, None)));
    assert!(pms.source().fetch_search_catalog().is_err());
    assert_eq!(pms.recorded().len(), 100);
}

#[test]
fn item_request_budget_is_global_and_allows_exact_completion() {
    for final_total in [100, 101] {
        let pms = CatalogPms::start(&[("1", "movie"), ("2", "show")], move |request| {
            (200, page(request, 1, Some(if request.library == "1" { 100 } else { final_total })))
        });
        let result = pms.source().fetch_search_catalog();
        if final_total == 100 { assert_eq!(result.unwrap().len(), 200); } else { assert!(result.is_err()); }
        assert_eq!(pms.recorded().len(), 200);
    }
}

#[test]
fn final_allowed_request_can_confirm_an_empty_page_but_cannot_be_exceeded() {
    for final_empty in [false, true] {
        let pms = CatalogPms::start(&[("1", "movie")], move |request| {
            (200, page(request, usize::from(!final_empty || request.offset < 199), None))
        });
        let result = pms.source().fetch_search_catalog();
        if final_empty { assert_eq!(result.unwrap().len(), 199); } else { assert!(result.is_err()); }
        assert_eq!(pms.recorded().len(), 200);
    }
}

#[test]
fn later_page_http_errors_keep_their_provider_codes_and_retryability() {
    for (status, expected_code, expected_retryable) in [
        (401, "NEEDS_AUTH", false),
        (403, "PERMISSION_DENIED", false),
        (404, "NOT_FOUND", false),
        (429, "NETWORK_UNAVAILABLE", true),
        (503, "NETWORK_UNAVAILABLE", true),
    ] {
        let pms = CatalogPms::start(&[("1", "movie")], move |request| {
            if request.offset == 0 { (200, page(request, 1, Some(2))) } else { (status, json!({})) }
        });
        match pms.source().fetch_search_catalog().err().unwrap() {
            crate::MediaError::Provider { code, retryable, .. } => {
                assert_eq!(code, expected_code);
                assert_eq!(retryable, expected_retryable);
            }
            other => panic!("unexpected error: {other:?}"),
        }
        assert_eq!(pms.recorded().len(), 2);
    }
}
