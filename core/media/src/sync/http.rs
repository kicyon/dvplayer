//! HTTP 细节：超时、限长、重试、手动重定向、Basic 鉴权与脱敏。
//!
//! 重定向不交给 reqwest 自动处理：跨主机跳转直接拒绝，避免把 `Authorization`
//! 带给另一台主机；HTTPS 降级到 HTTP 也拒绝。只在同 host 内跟随，最多 3 跳。
//!
//! 所有错误只保留类别与状态码，不拼 URL、用户名或请求头。

use std::io::Read;
use std::time::Duration;

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use reqwest::blocking::Client;
use reqwest::header::{HeaderMap, HeaderValue, ACCEPT_ENCODING, AUTHORIZATION, LOCATION};
use reqwest::{Method, StatusCode};
use url::Url;
use zeroize::Zeroizing;

use super::{ErrorCode, SyncError};

pub const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
pub const ERROR_BODY_LIMIT: usize = 4 * 1024;
pub const MAX_REDIRECTS: usize = 3;
pub const RETRY_ATTEMPTS: usize = 3;

#[derive(Clone, Debug, Default)]
pub struct RequestBudget {
    limit: usize,
    used: usize,
}

impl RequestBudget {
    pub fn new(limit: usize) -> Self {
        Self { limit, used: 0 }
    }

    pub fn spend(&mut self) -> Result<(), SyncError> {
        if self.used >= self.limit {
            return Err(SyncError::new(
                ErrorCode::RequestBudget,
                "本次同步请求数超过上限",
            ));
        }
        self.used += 1;
        Ok(())
    }

    pub fn remaining(&self) -> usize {
        self.limit.saturating_sub(self.used)
    }

    pub fn used(&self) -> usize {
        self.used
    }
}

/// Basic 凭据。原始串在 Drop 时清零；交给 reqwest 的 header 副本无法清零，
/// 这是 Rust HTTP 栈的已知限制，不写日志即可。
pub struct BasicAuth {
    header: Zeroizing<String>,
}

impl BasicAuth {
    pub fn new(username: &str, password: &str) -> Self {
        let raw = format!("{username}:{password}");
        let header = format!("Basic {}", B64.encode(raw.as_bytes()));
        // `raw` 在格式化后成为临时 String，离开作用域即释放；这里能控制的是 header。
        Self { header: Zeroizing::new(header) }
    }

    fn value(&self) -> HeaderValue {
        // base64 与 ASCII 用户名保证是合法 header 值；失败时给一个空值（服务端会 401）。
        HeaderValue::from_str(&self.header).unwrap_or(HeaderValue::from_static(""))
    }
}

#[derive(Clone, Copy, Debug)]
pub struct RetryPolicy {
    pub attempts: usize,
    pub base_delay_ms: u64,
    pub max_delay_ms: u64,
}

impl Default for RetryPolicy {
    fn default() -> Self {
        Self { attempts: RETRY_ATTEMPTS, base_delay_ms: 400, max_delay_ms: 5_000 }
    }
}

pub struct HttpClient {
    client: Client,
    retry: RetryPolicy,
}

pub struct HttpRequest<'a> {
    pub method: &'a str,
    pub url: Url,
    pub headers: Vec<(String, String)>,
    pub body: Option<&'a [u8]>,
    pub limit: usize,
    pub auth: Option<&'a BasicAuth>,
    /// HTTPS 下可预发 Basic，省一次 401 往返；HTTP 下先匿名、收到 401 再发。
    pub preemptive_auth: bool,
    pub follow_redirects: bool,
    pub idempotent: bool,
}

pub struct HttpResponse {
    pub status: u16,
    pub headers: HeaderMap,
    pub body: Vec<u8>,
    pub url: Url,
}

impl HttpResponse {
    pub fn etag(&self) -> String {
        self.headers
            .get("etag")
            .and_then(|value| value.to_str().ok())
            .unwrap_or("")
            .to_owned()
    }
}

impl HttpClient {
    pub fn new(allow_self_signed: bool) -> Result<Self, SyncError> {
        Self::with_timeouts(allow_self_signed, CONNECT_TIMEOUT, REQUEST_TIMEOUT, RetryPolicy::default())
    }

    pub fn with_timeouts(
        allow_self_signed: bool,
        connect_timeout: Duration,
        request_timeout: Duration,
        retry: RetryPolicy,
    ) -> Result<Self, SyncError> {
        let client = Client::builder()
            .connect_timeout(connect_timeout)
            .timeout(request_timeout)
            // 手动处理重定向，见模块注释。
            .redirect(reqwest::redirect::Policy::none())
            .danger_accept_invalid_certs(allow_self_signed)
            // 同步凭据不应被环境变量里的代理悄悄带走；需要代理时后续再显式加。
            .no_proxy()
            .user_agent(format!("DVPlayer/{}", env!("CARGO_PKG_VERSION")))
            .build()
            .map_err(|_| SyncError::internal("无法初始化网络客户端"))?;
        Ok(Self { client, retry })
    }

    /// 发送请求。GET/PROPFIND/PUT blob 这类幂等请求在网络错误、5xx、429 时重试。
    pub fn send(
        &self,
        request: HttpRequest<'_>,
        budget: &mut RequestBudget,
    ) -> Result<HttpResponse, SyncError> {
        let method = Method::from_bytes(request.method.as_bytes())
            .map_err(|_| SyncError::internal("HTTP 方法无效"))?;
        let mut attempt = 0;
        loop {
            attempt += 1;
            let result = self.send_once(&request, &method, budget);
            match result {
                Ok(response) => {
                    let retryable_status = matches!(
                        response.status,
                        429 | 500 | 502 | 503 | 504 | 507
                    );
                    if retryable_status
                        && request.idempotent
                        && response.status != 507
                        && attempt < self.retry.attempts
                    {
                        let wait = retry_after_ms(&response.headers)
                            .unwrap_or_else(|| self.backoff_ms(attempt));
                        sleep_ms(wait);
                        continue;
                    }
                    return Ok(response);
                }
                Err(error) => {
                    let retryable = error.retryable
                        && matches!(error.code, ErrorCode::Unreachable | ErrorCode::RateLimited);
                    if retryable && request.idempotent && attempt < self.retry.attempts {
                        sleep_ms(self.backoff_ms(attempt));
                        continue;
                    }
                    return Err(error);
                }
            }
        }
    }

    fn backoff_ms(&self, attempt: usize) -> u64 {
        let shift = (attempt.saturating_sub(1)).min(4) as u32;
        (self.retry.base_delay_ms << shift).min(self.retry.max_delay_ms)
    }

    fn send_once(
        &self,
        request: &HttpRequest<'_>,
        method: &Method,
        budget: &mut RequestBudget,
    ) -> Result<HttpResponse, SyncError> {
        let mut url = request.url.clone();
        let original_host = url.host_str().unwrap_or("").to_owned();
        let mut redirects = 0usize;
        let mut auth_sent = request.preemptive_auth;
        let mut tried_auth = false;

        loop {
            budget.spend()?;
            let mut builder = self.client.request(method.clone(), url.clone());
            builder = builder.header(ACCEPT_ENCODING, "identity");
            for (name, value) in &request.headers {
                builder = builder.header(name.as_str(), value.as_str());
            }
            if let (Some(auth), true) = (request.auth, auth_sent) {
                builder = builder.header(AUTHORIZATION, auth.value());
            }
            if let Some(body) = request.body {
                builder = builder.body(body.to_vec());
            }

            let response = builder.send().map_err(classify_error)?;
            let status = response.status();

            // HTTP 下先匿名：收到 401 再用凭据重试一次（同一调用内）。
            if status == StatusCode::UNAUTHORIZED
                && request.auth.is_some()
                && !auth_sent
                && !tried_auth
            {
                tried_auth = true;
                auth_sent = true;
                continue;
            }

            if request.follow_redirects && is_redirect(status) {
                if redirects >= MAX_REDIRECTS {
                    return Err(SyncError::new(
                        ErrorCode::Unreachable,
                        "重定向次数过多",
                    )
                    .non_retryable());
                }
                let Some(location) = response
                    .headers()
                    .get(LOCATION)
                    .and_then(|value| value.to_str().ok())
                else {
                    return Err(SyncError::new(
                        ErrorCode::Unreachable,
                        "重定向缺少目标地址",
                    ));
                };
                let next = url
                    .join(location)
                    .map_err(|_| SyncError::new(ErrorCode::Unreachable, "重定向地址无效"))?;
                if !matches!(next.scheme(), "http" | "https") || next.host_str().is_none() {
                    return Err(SyncError::new(ErrorCode::Unreachable, "重定向地址无效"));
                }
                if url.scheme() == "https" && next.scheme() == "http" {
                    return Err(SyncError::new(
                        ErrorCode::Unreachable,
                        "拒绝 HTTPS 降级重定向",
                    )
                    .non_retryable());
                }
                if !next.username().is_empty() || next.password().is_some() {
                    return Err(SyncError::new(
                        ErrorCode::Unreachable,
                        "重定向地址包含用户名或密码",
                    )
                    .non_retryable());
                }
                if next.host_str() != Some(original_host.as_str()) {
                    // 跨主机一律拒绝：不把凭据或 WebDAV 请求带到另一台主机。
                    return Err(SyncError::new(
                        ErrorCode::Unreachable,
                        "拒绝跨主机重定向",
                    )
                    .non_retryable());
                }
                // 同 host 的 http→https 可以保留凭据；其它跳到别的端口仍同 host。
                url = next;
                redirects += 1;
                continue;
            }

            let limited = read_body(response, request.limit)?;
            return Ok(HttpResponse {
                status: status.as_u16(),
                headers: limited.headers,
                body: limited.body,
                url,
            });
        }
    }
}

fn is_redirect(status: StatusCode) -> bool {
    matches!(status.as_u16(), 301 | 302 | 303 | 307 | 308)
}

fn read_body(
    response: reqwest::blocking::Response,
    limit: usize,
) -> Result<HttpResponse, SyncError> {
    let status = response.status().as_u16();
    let url = response.url().clone();
    let headers = response.headers().clone();
    if let Some(length) = response.content_length() {
        if length > limit as u64 {
            return Err(SyncError::too_large("响应超过大小上限"));
        }
    }
    let mut body = Vec::new();
    response
        .take(limit as u64 + 1)
        .read_to_end(&mut body)
        .map_err(|_| SyncError::new(ErrorCode::Unreachable, "读取响应失败"))?;
    if body.len() > limit {
        return Err(SyncError::too_large("响应超过大小上限"));
    }
    Ok(HttpResponse {
        status,
        headers,
        body,
        url,
    })
}

/// TLS/证书错误关键词，覆盖两种 TLS 栈的错误文本：
/// - Android 走 rustls：`invalid peer certificate: ...`、
///   `received fatal alert: Certificate...`；
/// - 桌面走 native-tls：Windows SChannel 的 `failed to perform handshake: ...`、
///   macOS Security.framework 的证书/SSL 系统消息（含 certificate / SSL 字样）。
const TLS_ERROR_KEYWORDS: [&str; 4] = ["certificate", "tls", "ssl", "handshake"];

/// 遍历错误的 source 链判断是否 TLS/证书错误。
///
/// 不对顶层错误文本做子串匹配：reqwest 顶层 Display 是
/// `error sending request for url (...)`，带着完整 URL——URL 里恰好含
/// ssl/tls/certificate 时任何连接失败都会被误判成证书错误。真正的 TLS
/// 错误文本在 source 链里（rustls / native-tls 的错误都挂在链上），
/// 因此从 `source()` 开始逐层向下找，顶层消息不参与匹配。
pub(crate) fn source_chain_is_tls(error: &dyn std::error::Error) -> bool {
    let mut current = error.source();
    while let Some(source) = current {
        let lower = source.to_string().to_ascii_lowercase();
        if TLS_ERROR_KEYWORDS.iter().any(|keyword| lower.contains(keyword)) {
            return true;
        }
        current = source.source();
    }
    false
}

fn classify_error(error: reqwest::Error) -> SyncError {
    if error.is_timeout() {
        return SyncError::new(ErrorCode::Unreachable, "请求超时");
    }
    if error.is_connect() {
        // 只看错误类别与 source 链文本，不把任何地址带进返回消息。
        if source_chain_is_tls(&error) {
            return SyncError::new(ErrorCode::TlsError, "证书校验失败");
        }
        return SyncError::new(ErrorCode::Unreachable, "无法连接服务器");
    }
    if error.is_body() || error.is_decode() {
        return SyncError::new(ErrorCode::Unreachable, "响应内容读取失败");
    }
    SyncError::new(ErrorCode::Unreachable, "网络请求失败")
}

pub fn status_error(status: u16) -> SyncError {
    match status {
        401 | 403 => SyncError::new(ErrorCode::AuthFailed, "WebDAV 账号或应用密码无效"),
        412 => SyncError::new(ErrorCode::Conflict, "远端数据已被其他设备更新"),
        429 => SyncError::new(ErrorCode::RateLimited, "服务器限流"),
        507 => SyncError::new(ErrorCode::NoSpace, "远端空间不足"),
        404 => SyncError::new(ErrorCode::RemoteMissing, "远端同步数据不存在"),
        _ => SyncError::new(ErrorCode::Unreachable, "服务器返回错误"),
    }
}

pub fn status_message(status: u16) -> String {
    format!("HTTP {status}")
}

pub fn retry_after_ms(headers: &HeaderMap) -> Option<u64> {
    let value = headers.get("retry-after")?.to_str().ok()?;
    let seconds: u64 = value.trim().parse().ok()?;
    Some(seconds.saturating_mul(1000).min(60_000))
}

fn sleep_ms(ms: u64) {
    if ms > 0 {
        std::thread::sleep(Duration::from_millis(ms));
    }
}

/// 诊断/日志里唯一允许出现的远端标识。
pub fn redacted_target(base_url: &str) -> String {
    match Url::parse(base_url.trim()) {
        Ok(url) => {
            let mut out = format!("{}://", url.scheme());
            out.push_str(url.host_str().unwrap_or(""));
            if let Some(port) = url.port() {
                out.push_str(&format!(":{port}"));
            }
            out
        }
        Err(_) => "（无效地址）".to_owned(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn budget_enforces_limit() {
        let mut budget = RequestBudget::new(2);
        assert!(budget.spend().is_ok());
        assert!(budget.spend().is_ok());
        assert_eq!(
            budget.spend().unwrap_err().code,
            ErrorCode::RequestBudget
        );
        assert_eq!(budget.used(), 2);
    }

    #[test]
    fn redaction_keeps_only_scheme_host_port() {
        assert_eq!(
            redacted_target("https://user:pass@dav.example.com:8443/dav/Query?x=1"),
            "https://dav.example.com:8443"
        );
        assert_eq!(redacted_target("not a url"), "（无效地址）");
    }

    #[test]
    fn auth_header_is_basic_utf8() {
        let auth = BasicAuth::new("用户", "päss");
        assert!(auth.header.starts_with("Basic "));
        let raw = B64.decode(&auth.header[6..]).unwrap();
        assert_eq!(String::from_utf8(raw).unwrap(), "用户:päss");
    }

    #[test]
    fn retry_after_seconds_are_capped() {
        let mut headers = HeaderMap::new();
        headers.insert("retry-after", HeaderValue::from_static("5"));
        assert_eq!(retry_after_ms(&headers), Some(5000));
        headers.insert("retry-after", HeaderValue::from_static("9999"));
        assert_eq!(retry_after_ms(&headers), Some(60_000));
        headers.insert("retry-after", HeaderValue::from_static("Wed, 21 Oct 2015 07:28:00 GMT"));
        assert_eq!(retry_after_ms(&headers), None);
    }

    #[test]
    fn anonymous_http_then_401_retries_with_auth() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let mut authorized = 0;
            for _ in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buffer = [0u8; 4096];
                let read = stream.read(&mut buffer).unwrap();
                let request = String::from_utf8_lossy(&buffer[..read]);
                let has_auth = request
                    .lines()
                    .any(|line| line.to_ascii_lowercase().starts_with("authorization:"));
                if has_auth {
                    authorized += 1;
                    let body = b"ok";
                    let response = format!(
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    stream.write_all(response.as_bytes()).unwrap();
                    stream.write_all(body).unwrap();
                } else {
                    let response = "HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"mock\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    stream.write_all(response.as_bytes()).unwrap();
                }
            }
            authorized
        });
        let client = HttpClient::with_timeouts(
            false,
            Duration::from_secs(2),
            Duration::from_secs(2),
            RetryPolicy { attempts: 1, base_delay_ms: 1, max_delay_ms: 1 },
        )
        .unwrap();
        let auth = BasicAuth::new("u", "p");
        let url = Url::parse(&format!("http://{addr}/dav/")).unwrap();
        let mut budget = RequestBudget::new(4);
        let response = client
            .send(
                HttpRequest {
                    method: "GET",
                    url,
                    headers: vec![],
                    body: None,
                    limit: 1024,
                    auth: Some(&auth),
                    preemptive_auth: false,
                    follow_redirects: true,
                    idempotent: true,
                },
                &mut budget,
            )
            .unwrap();
        assert_eq!(response.status, 200);
        assert_eq!(server.join().unwrap(), 1);
    }

    #[derive(Debug)]
    struct ChainError {
        message: String,
        source: Option<Box<dyn std::error::Error>>,
    }

    impl ChainError {
        fn new(message: &str) -> Self {
            Self { message: message.to_owned(), source: None }
        }

        fn with_source(self, source: Box<dyn std::error::Error>) -> Self {
            Self { source: Some(source), ..self }
        }
    }

    impl std::fmt::Display for ChainError {
        fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            formatter.write_str(&self.message)
        }
    }

    impl std::error::Error for ChainError {
        fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
            self.source.as_ref().map(|source| &**source as &(dyn std::error::Error + 'static))
        }
    }

    #[test]
    fn tls_detection_walks_source_chain_not_top_level() {
        // reqwest 顶层消息带完整 URL：URL 里含 ssl/tls/certificate 也不参与判断，
        // 否则任何连接失败都会被误判成证书错误（修复前的反向失效）。
        let url_with_keywords =
            ChainError::new("error sending request for url (https://ssl.example.com/dav)");
        assert!(!source_chain_is_tls(&url_with_keywords));

        // rustls（Android）：证书错误文本在 source 链里（修复前的正向失效）。
        let rustls_like = ChainError::new("error sending request for url (https://dav.example.com/dav)")
            .with_source(Box::new(ChainError::new("invalid peer certificate: unknown issuer")));
        assert!(source_chain_is_tls(&rustls_like));

        // native-tls（Windows SChannel）：握手失败文本同样在 source 链里。
        let schannel_like = ChainError::new("error sending request for url (https://dav.example.com/dav)")
            .with_source(Box::new(ChainError::new(
                "failed to perform handshake: the certificate is not trusted",
            )));
        assert!(source_chain_is_tls(&schannel_like));

        // 多层遍历：关键词在第三层也要能找到。
        let deep = ChainError::new("error sending request for url (https://tls.example.com/dav)")
            .with_source(Box::new(
                ChainError::new("connection closed").with_source(Box::new(ChainError::new(
                    "received fatal alert: CertificateExpired",
                ))),
            ));
        assert!(source_chain_is_tls(&deep));

        // 纯连接失败、链上没有任何 TLS 关键词：不误判。
        let plain = ChainError::new("error sending request for url (https://dav.example.com/dav)")
            .with_source(Box::new(ChainError::new("connection refused")));
        assert!(!source_chain_is_tls(&plain));
    }

}
