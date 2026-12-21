//! 测试专用的最小 HTTP/1.1 服务器。
//!
//! 不引第三方 mock 框架：本项目现有测试都是手写 `TcpListener` 的写法
//! （见 `sources/mod.rs`），这里把它抽成可复用的小工具，供 115 的登录、
//! 列表、取链测试排队返回固定响应。

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

#[derive(Clone, Debug)]
pub(crate) struct Request {
    pub method: String,
    /// 含 query 的原始路径。
    pub path: String,
    pub headers: HashMap<String, String>,
    pub body: String,
}

pub(crate) struct Reply {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
    pub delay: Duration,
    handler: Option<Box<dyn Fn(&Request) -> Reply + Send>>,
}

impl Reply {
    pub fn json(status: u16, body: &str) -> Self {
        Self {
            status,
            headers: vec![("Content-Type".into(), "application/json".into())],
            body: body.as_bytes().to_vec(),
            delay: Duration::ZERO,
            handler: None,
        }
    }

    pub fn text(status: u16, body: &str) -> Self {
        Self {
            status,
            headers: vec![("Content-Type".into(), "text/plain".into())],
            body: body.as_bytes().to_vec(),
            delay: Duration::ZERO,
            handler: None,
        }
    }

    pub fn redirect(status: u16, location: &str, cookies: &[(&str, &str)]) -> Self {
        let mut headers = vec![("Location".into(), location.to_owned())];
        for (name, value) in cookies {
            headers.push(((*name).into(), (*value).into()));
        }
        Self {
            status,
            headers,
            body: Vec::new(),
            delay: Duration::ZERO,
            handler: None,
        }
    }

    pub fn dynamic(handler: impl Fn(&Request) -> Reply + Send + 'static) -> Self {
        Self {
            status: 200,
            headers: Vec::new(),
            body: Vec::new(),
            delay: Duration::ZERO,
            handler: Some(Box::new(move |request| handler(request))),
        }
    }

    pub fn bytes(status: u16, content_type: &str, body: &[u8]) -> Self {
        Self {
            status,
            headers: vec![("Content-Type".into(), content_type.into())],
            body: body.to_vec(),
            delay: Duration::ZERO,
            handler: None,
        }
    }

    /// 追加响应头（重复调用会叠加），用于 `Set-Cookie` 这类固定头。
    pub fn with_headers(mut self, headers: &[(&str, &str)]) -> Self {
        self.headers.extend(
            headers
                .iter()
                .map(|(name, value)| ((*name).to_owned(), (*value).to_owned())),
        );
        self
    }

    pub fn delayed(mut self, delay: Duration) -> Self {
        self.delay = delay;
        self
    }
}

pub(crate) struct MockServer {
    base: String,
    requests: Arc<Mutex<Vec<Request>>>,
    shutdown: Arc<AtomicBool>,
    handle: Option<JoinHandle<()>>,
}

impl MockServer {
    pub fn start(replies: Vec<Reply>) -> Self {
        Self::launch(
            replies
                .into_iter()
                .collect::<std::collections::VecDeque<Reply>>(),
            None,
        )
    }

    pub fn start_handler(
        handler: impl Fn(&Request) -> Reply + Send + Sync + 'static,
    ) -> Self {
        Self::launch(std::collections::VecDeque::new(), Some(Arc::new(handler)))
    }

    fn launch(
        replies: std::collections::VecDeque<Reply>,
        default_handler: Option<Arc<dyn Fn(&Request) -> Reply + Send + Sync + 'static>>,
    ) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("mock server bind");
        listener
            .set_nonblocking(true)
            .expect("mock server nonblocking");
        let base = format!("http://{}", listener.local_addr().unwrap());
        let requests = Arc::new(Mutex::new(Vec::new()));
        let shutdown = Arc::new(AtomicBool::new(false));
        let recorded = requests.clone();
        let stop = shutdown.clone();
        let queue = Arc::new(Mutex::new(replies));
        let handle = thread::spawn(move || {
            while !stop.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        // macOS/BSD 上从非阻塞 listener accept 出的 socket 会继承
                        // O_NONBLOCK，read_request 首次 read 立刻拿到 EAGAIN 并被
                        // 当作致命错误，连接线程提前退出（客户端表现为 Connection
                        // reset）。这里设回阻塞模式；读侧另有 2s 超时兜底。
                        if stream.set_nonblocking(false).is_err() {
                            continue;
                        }
                        // 每条连接单独处理：客户端连接池里可能同时存在多条连接，
                        // 串行 accept 会让后面的请求排在慢连接后面。
                        let queue = queue.clone();
                        let recorded = recorded.clone();
                        let default_handler = default_handler.clone();
                        thread::spawn(move || {
                            let Some((request, mut stream)) = read_request(stream) else {
                                return;
                            };
                            if let Ok(mut guard) = recorded.lock() {
                                guard.push(request.clone());
                            }
                            let reply = queue
                                .lock()
                                .ok()
                                .and_then(|mut queue| queue.pop_front())
                                .map(|reply| match reply.handler {
                                    Some(handler) => handler(&request),
                                    None => reply,
                                })
                                .or_else(|| default_handler.map(|handler| handler(&request)))
                                .unwrap_or_else(|| Reply::text(500, "mock replies exhausted"));
                            if !reply.delay.is_zero() {
                                thread::sleep(reply.delay);
                            }
                            let _ = write_reply(&mut stream, reply);
                        });
                    }
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(2));
                    }
                    Err(_) => break,
                }
            }
        });
        Self {
            base,
            requests,
            shutdown,
            handle: Some(handle),
        }
    }

    pub fn base(&self) -> &str {
        &self.base
    }

    pub fn requests(&self) -> Vec<Request> {
        self.requests.lock().map(|guard| guard.clone()).unwrap_or_default()
    }
}

impl Drop for MockServer {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Relaxed);
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

fn read_request(mut stream: TcpStream) -> Option<(Request, TcpStream)> {
    stream.set_read_timeout(Some(Duration::from_secs(2))).ok()?;
    let mut raw = Vec::new();
    let mut buffer = [0u8; 4096];
    let header_end = loop {
        let read = stream.read(&mut buffer).ok()?;
        if read == 0 {
            return None;
        }
        raw.extend_from_slice(&buffer[..read]);
        if let Some(position) = find_header_end(&raw) {
            break position;
        }
        if raw.len() > 64 * 1024 {
            return None;
        }
    };
    let head = String::from_utf8_lossy(&raw[..header_end]).into_owned();
    let mut lines = head.split("\r\n");
    let request_line = lines.next()?;
    let mut parts = request_line.split_whitespace();
    let method = parts.next()?.to_owned();
    let path = parts.next()?.to_owned();
    let mut headers = HashMap::new();
    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_owned());
        }
    }
    let content_length = headers
        .get("content-length")
        .and_then(|value| value.parse::<usize>().ok())
        .unwrap_or(0);
    let body_start = header_end + 4;
    while raw.len() < body_start + content_length {
        let read = stream.read(&mut buffer).ok()?;
        if read == 0 {
            break;
        }
        raw.extend_from_slice(&buffer[..read]);
    }
    let body = raw
        .get(body_start..body_start + content_length)
        .map(|bytes| String::from_utf8_lossy(bytes).into_owned())
        .unwrap_or_default();
    Some((
        Request {
            method,
            path,
            headers,
            body,
        },
        stream,
    ))
}

fn find_header_end(raw: &[u8]) -> Option<usize> {
    raw.windows(4).position(|window| window == b"\r\n\r\n")
}

fn write_reply(stream: &mut TcpStream, reply: Reply) -> std::io::Result<()> {
    let reason = match reply.status {
        200 => "OK",
        302 => "Found",
        404 => "Not Found",
        500 => "Internal Server Error",
        503 => "Service Unavailable",
        _ => "Mock",
    };
    let mut head = format!(
        "HTTP/1.1 {} {}\r\nContent-Length: {}\r\nConnection: close\r\n",
        reply.status,
        reason,
        reply.body.len()
    );
    for (name, value) in &reply.headers {
        head.push_str(name);
        head.push_str(": ");
        head.push_str(value);
        head.push_str("\r\n");
    }
    head.push_str("\r\n");
    stream.write_all(head.as_bytes())?;
    stream.write_all(&reply.body)?;
    stream.flush()
}
