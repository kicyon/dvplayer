//! Exercise the public MediaSource path, rather than only the unused v2 helpers.
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use serde_json::{json, Value};
use url::Url;

use super::{discovery::Candidate, mapping, routes::Routes};
use crate::sources::{MediaSource, SourceConfig};

const TOKEN: &str = "TEST_PMS_TOKEN";
const MACHINE: &str = "pms-machine-not-the-local-card-id";

#[derive(Clone, Debug)]
struct Request {
    method: String,
    target: String,
    token: Option<String>,
}

impl Request {
    fn parameters(&self) -> HashMap<String, String> {
        Url::parse(&format!("http://fixture{}", self.target)).unwrap()
            .query_pairs().into_owned().collect()
    }
}

type Replies = Arc<Mutex<HashMap<String, (u16, Value)>>>;

struct Pms {
    base: String,
    requests: Arc<Mutex<Vec<Request>>>,
    replies: Replies,
    stop: Arc<AtomicBool>,
    worker: Option<thread::JoinHandle<()>>,
}

impl Pms {
    fn start() -> Self {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let replies: Replies = Arc::new(Mutex::new(HashMap::new()));
        let requests = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let (server_replies, server_requests, server_stop) = (replies.clone(), requests.clone(), stop.clone());
        let worker = thread::spawn(move || {
            while !server_stop.load(Ordering::Relaxed) {
                let (mut stream, _) = match listener.accept() {
                    Ok(pair) => pair,
                    Err(_) => { thread::sleep(Duration::from_millis(2)); continue; }
                };
                // BSD/macOS accept() inherits O_NONBLOCK from the listener;
                // Linux does not. Writes need a blocking socket.
                stream.set_nonblocking(false).unwrap();
                stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
                let mut reader = BufReader::new(&stream);
                let mut first = String::new();
                if reader.read_line(&mut first).is_err() { continue; }
                let mut token = None;
                loop {
                    let mut line = String::new();
                    match reader.read_line(&mut line) {
                        Ok(0) | Err(_) => break,
                        Ok(_) if line == "\r\n" => break,
                        Ok(_) => {}
                    }
                    if let Some((name, value)) = line.split_once(':') {
                        if name.eq_ignore_ascii_case("x-plex-token") { token = Some(value.trim().to_owned()); }
                    }
                }
                let mut fields = first.split_ascii_whitespace();
                let method = fields.next().unwrap_or_default().to_owned();
                let target = fields.next().unwrap_or_default().to_owned();
                server_requests.lock().unwrap().push(Request { method, target: target.clone(), token });
                let path = target.split('?').next().unwrap_or("/");
                let (status, body) = server_replies.lock().unwrap().get(path).cloned()
                    .unwrap_or((404, json!({})));
                let body = body.to_string();
                let _ = write!(stream, "HTTP/1.1 {status} Fixture\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
            }
        });
        let server = Self { base, requests, replies, stop, worker: Some(worker) };
        server.set("/identity", 200, json!({"MediaContainer":{"machineIdentifier":MACHINE}}));
        server.set("/", 200, json!({"MediaContainer":{"machineIdentifier":MACHINE,"friendlyName":"Family Plex"}}));
        server.set("/library/sections", 200, json!({"MediaContainer":{"Directory":[]}}));
        server
    }

    fn set(&self, path: &str, status: u16, body: Value) {
        self.replies.lock().unwrap().insert(path.to_owned(), (status, body));
    }

    fn config(&self) -> SourceConfig {
        serde_json::from_value(json!({
            "id":"local-card-id", "name":"Plex", "kind":"plex", "base":self.base, "password":TOKEN
        })).unwrap()
    }

    fn recorded(&self) -> Vec<Request> { self.requests.lock().unwrap().clone() }
}

impl Drop for Pms {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(worker) = self.worker.take() { worker.join().unwrap(); }
    }
}

#[test]
fn manual_source_bootstraps_real_machine_and_preserves_custom_name() {
    let pms = Pms::start();
    let mut source = mapping::create(&pms.config());
    source.login().unwrap();
    assert_eq!(source.name(), "Family Plex");
    let requests = pms.recorded();
    assert_eq!(requests[0].target, "/identity");
    assert_eq!(requests[0].token, None);
    assert_eq!(requests[1].token.as_deref(), Some(TOKEN));
    let mut config = pms.config();
    config.name = "My custom title".into();
    let mut source = mapping::create(&config);
    source.login().unwrap();
    assert_eq!(source.name(), "My custom title");
}

#[test]
fn root_redirect_can_use_authenticated_sections_without_machine_identifier() {
    let pms = Pms::start();
    pms.set("/", 302, json!({}));
    mapping::create(&pms.config()).login().unwrap();
    assert_eq!(pms.recorded().last().unwrap().target, "/library/sections");
}

#[test]
fn auth_failure_is_not_hidden_by_sections_fallback() {
    let pms = Pms::start();
    pms.set("/", 401, json!({}));
    let error = mapping::create(&pms.config()).login().unwrap_err();
    assert!(matches!(error, crate::MediaError::Provider { code: "NEEDS_AUTH", .. }));
    assert_eq!(pms.recorded().len(), 2);
}

#[test]
fn manual_route_stays_bound_to_the_authenticated_machine() {
    let pms = Pms::start();
    let routes = Routes::manual("local-card-id".into(), TOKEN, &pms.base, "").unwrap();
    routes.pick(false).unwrap();
    pms.set("/identity", 200, json!({"MediaContainer":{"machineIdentifier":"another-server"}}));
    let error = routes.pick(true).err().unwrap();
    assert_eq!(error.code, "ROUTE_IDENTITY_MISMATCH");
    assert_eq!(pms.recorded().last().unwrap().token, None);
}

#[test]
fn missing_token_keeps_needs_auth_on_repeated_login_without_network() {
    let pms = Pms::start();
    let mut config = pms.config();
    config.password.clear();
    let mut source = mapping::create(&config);
    for _ in 0..2 {
        assert!(matches!(source.login().unwrap_err(), crate::MediaError::Provider { code: "NEEDS_AUTH", .. }));
    }
    assert!(pms.recorded().is_empty());
}

#[test]
fn user_search_punctuation_round_trips_as_one_query_value() {
    let pms = Pms::start();
    pms.set("/hubs/search", 200, json!({"MediaContainer":{"Hub":[]}}));
    let query = "Rock & Roll #1 = 100% / 中文";
    mapping::create(&pms.config()).search(query).unwrap();
    let requests = pms.recorded();
    let request = requests.iter().find(|r| r.target.starts_with("/hubs/search?")).unwrap();
    assert_eq!(request.parameters().get("query").map(String::as_str), Some(query));
    assert!(!request.target.contains(TOKEN));
}

#[test]
fn progress_and_stop_use_existing_trait_and_milliseconds() {
    let pms = Pms::start();
    pms.set("/:/timeline", 200, json!({"MediaContainer":{}}));
    let source = mapping::create(&pms.config());
    source.report_progress("rating:42", 123, 3600).unwrap();
    source.report_stopped("rating:42", 125, 3600).unwrap();
    source.report_stopped("rating:42", 126, 0).unwrap();
    let reports: Vec<_> = pms.recorded().into_iter().filter(|r| r.target.starts_with("/:/timeline?")).collect();
    assert_eq!(reports.len(), 3);
    for request in &reports {
        assert_eq!(request.method, "POST");
        assert_eq!(request.token.as_deref(), Some(TOKEN));
        assert_eq!(request.parameters()["ratingKey"], "rating:42");
        assert_eq!(request.parameters()["key"], "/library/metadata/rating:42");
        assert_eq!(request.parameters()["identifier"], "com.plexapp.plugins.library");
    }
    assert_eq!(reports[0].parameters()["state"], "playing");
    assert_eq!(reports[0].parameters()["time"], "123000");
    assert_eq!(reports[0].parameters()["duration"], "3600000");
    assert_eq!(reports[1].parameters()["state"], "stopped");
    assert_eq!(reports[1].parameters()["time"], "125000");
    assert!(!reports[2].parameters().contains_key("duration"));
}

#[test]
fn library_cover_and_builtin_artwork_remain_same_origin() {
    let pms = Pms::start();
    pms.set("/library/sections", 200, json!({"MediaContainer":{"Directory":[{
        "key":"1", "title":"Movies", "type":"movie",
        "thumb":"/:/resources/movie.png", "composite":"/library/sections/1/composite/123"
    }]}}));
    let source = mapping::create(&pms.config());
    assert_eq!(source.libraries().unwrap()[0].poster_path.as_deref(), Some("/library/sections/1/composite/123"));
    let image = source.image_source("/:/resources/movie.png").unwrap();
    assert_eq!(image.url, format!("{}/:/resources/movie.png", pms.base));
    assert!(!image.url.contains(TOKEN));
    assert!(source.image_source("https://untrusted.invalid/image.png").is_err());
    assert!(source.image_source("/library/%2e%2e/admin").is_err());
    let route = Candidate::manual("source", "https://example.invalid/proxy%2Fprefix").unwrap();
    assert_eq!(route.endpoint("/library/metadata/1").unwrap().path(), "/proxy%2Fprefix/library/metadata/1");
}

#[test]
fn playback_uses_item_title_and_codecs_instead_of_source_name_and_container() {
    let pms = Pms::start();
    pms.set("/library/metadata/42", 200, json!({"MediaContainer":{"Metadata":[{
        "ratingKey":"42", "title":"Test Movie", "summary":"A plot", "thumb":"/library/metadata/42/thumb/1",
        "duration":3600000, "viewOffset":123000,
        "Media":[{"container":"mkv", "videoCodec":"hevc", "audioCodec":"eac3", "Part":[{"key":"/library/parts/42/1/file.mkv"}]}]
    }]}}));
    let played = mapping::create(&pms.config()).play_source("42").unwrap();
    assert_eq!(played.title, "Test Movie");
    assert_eq!(played.video_codec.as_deref(), Some("hevc"));
    assert_eq!(played.audio_codec.as_deref(), Some("eac3"));
    assert_eq!(played.position_seconds, 123);
    assert_eq!(played.duration_seconds, 3600);
    assert_eq!(played.overview.as_deref(), Some("A plot"));
    assert!(!played.url.contains(TOKEN));
}

#[test]
fn counts_accept_string_total_size() {
    let pms = Pms::start();
    pms.set("/library/sections", 200, json!({"MediaContainer":{"Directory":[
        {"type":"movie","key":"1","title":"Movies"},
        {"type":"show","key":"2","title":"Shows"},
    ]}}));
    // Plex 个别版本把 totalSize 回成字符串：number() 要回退解析，
    // 不能像 as_u64() 那样静默跳过导致统计偏低。
    pms.set("/library/sections/1/all", 200, json!({"MediaContainer":{"totalSize":"42"}}));
    pms.set("/library/sections/2/all", 200, json!({"MediaContainer":{"totalSize":7}}));
    let counts = mapping::create(&pms.config()).counts().unwrap();
    assert_eq!(counts.movies, Some(42));
    assert_eq!(counts.series, Some(7));
}

#[test]
fn counts_sum_each_type_across_sections_and_skip_unusable_rows() {
    let pms = Pms::start();
    pms.set("/library/sections", 200, json!({"MediaContainer":{"Directory":[
        {"type":"movie","key":"1","title":"Movies A"},
        {"type":"movie","key":"2","title":"Movies B"},
        {"type":"show","key":"3","title":"Shows A"},
        {"type":"show","key":"4","title":"Shows B"},
        {"type":"music","key":"5","title":"Music"},
        {"type":"movie","title":"Missing key"},
    ]}}));
    pms.set("/library/sections/1/all", 200, json!({"MediaContainer":{"totalSize":10}}));
    pms.set("/library/sections/2/all", 200, json!({"MediaContainer":{"totalSize":5}}));
    pms.set("/library/sections/3/all", 200, json!({"MediaContainer":{"totalSize":3}}));
    pms.set("/library/sections/4/all", 200, json!({"MediaContainer":{"totalSize":4}}));
    let counts = mapping::create(&pms.config()).counts().unwrap();
    // movie / show 各自跨库累加；music 类型与缺 key 的条目不发请求、不计入。
    assert_eq!(counts.movies, Some(15));
    assert_eq!(counts.series, Some(7));
    let all_requests: Vec<_> = pms.recorded().into_iter()
        .filter(|request| {
            let path = request.target.split('?').next().unwrap_or("/");
            path.starts_with("/library/sections/") && path.ends_with("/all")
        })
        .collect();
    assert_eq!(all_requests.len(), 4);
    for request in &all_requests {
        // 「只要总数」的请求口径：Size=1、从头取，不解析条目。
        assert_eq!(request.parameters()["X-Plex-Container-Size"], "1", "{}", request.target);
        assert_eq!(request.parameters()["X-Plex-Container-Start"], "0", "{}", request.target);
    }
}

#[test]
fn counts_skip_sections_without_a_usable_total() {
    let pms = Pms::start();
    pms.set("/library/sections", 200, json!({"MediaContainer":{"Directory":[
        {"type":"movie","key":"1","title":"Readable"},
        {"type":"movie","key":"2","title":"Endpoint error"},
        {"type":"show","key":"3","title":"No totalSize"},
        {"type":"show","key":"4","title":"Non-numeric totalSize"},
    ]}}));
    pms.set("/library/sections/1/all", 200, json!({"MediaContainer":{"totalSize":8}}));
    // key 2 不设回复：假服务器回 404，该库跳过。
    pms.set("/library/sections/3/all", 200, json!({"MediaContainer":{"size":10}}));
    pms.set("/library/sections/4/all", 200, json!({"MediaContainer":{"totalSize":"many"}}));
    let counts = mapping::create(&pms.config()).counts().unwrap();
    // 只有 key 1 的 8 计入；接口报错、缺 totalSize、totalSize 非数字都跳过，
    // series 一个可用值都没有时保持 None（界面不画占位）。
    assert_eq!(counts.movies, Some(8));
    assert_eq!(counts.series, None);
}

#[test]
fn counts_fail_when_no_section_reports_a_total() {
    let pms = Pms::start();
    pms.set("/library/sections", 200, json!({"MediaContainer":{"Directory":[
        {"type":"movie","key":"1","title":"Broken"},
    ]}}));
    // /library/sections/1/all 未设回复 → 404，没有任何库能给出数字。
    let error = mapping::create(&pms.config()).counts().unwrap_err();
    assert!(matches!(error, crate::MediaError::Other(_)), "unexpected error: {error:?}");
}
