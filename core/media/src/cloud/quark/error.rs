//! 夸克网盘核心的错误分类、限速、重试与响应边界。
//!
//! 语义与另一分支 `cloud/p115` 的同名实现一致（错误码、重试策略、令牌桶、
//! 大小上限），本阶段先放在夸克子模块内，等 115 的 PR 合并后再提升到
//! `cloud/mod.rs` 共用。

use std::io::Read;
use std::sync::{Arc, LazyLock, Mutex};
use std::time::{Duration, Instant};

/// 机器可读的错误类别。界面按 [`CloudError::code`] 决定文案与是否重试，
/// 不解析 message。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CloudErrorKind {
    /// Cookie 失效、被踢下线、扫码会话过期。
    AuthExpired,
    /// 夸克限流 / 频控。可以稍后重试，但不要立刻重打。
    RateLimited,
    /// 风控拦截（人机校验、异常流量）。重试通常无效。
    RiskControl,
    /// 接口形态变了：非 JSON、字段缺失、域名不在允许列表。
    ProviderChanged,
    /// 连接失败、DNS、TLS、被重置。
    Network,
    /// 请求超时（连接超时或整体超时）。
    Timeout,
    /// 响应超过上限，主动截断。
    TooLarge,
    /// 响应是 JSON 但结构不符合预期。
    InvalidResponse,
    /// 文件 / 目录不存在或已删除。
    NotFound,
    /// 当前阶段不支持的能力。
    Unsupported,
    /// 调用方参数错误（空 fid、未知操作等）。
    InvalidInput,
    /// 本模块内部状态异常。
    Internal,
}

impl CloudErrorKind {
    /// 输出给界面的稳定错误码。
    pub fn code(self) -> &'static str {
        match self {
            Self::AuthExpired => "AUTH_EXPIRED",
            Self::RateLimited => "RATE_LIMITED",
            Self::RiskControl => "RISK_CONTROL",
            Self::ProviderChanged => "PROVIDER_CHANGED",
            Self::Network => "NETWORK_UNAVAILABLE",
            Self::Timeout => "TIMEOUT",
            Self::TooLarge => "RESPONSE_TOO_LARGE",
            Self::InvalidResponse => "PROVIDER_RESPONSE_INVALID",
            Self::NotFound => "NOT_FOUND",
            Self::Unsupported => "UNSUPPORTED",
            Self::InvalidInput => "INVALID_ARGUMENT",
            Self::Internal => "INTERNAL",
        }
    }

    /// 默认是否值得原样重试。AUTH_EXPIRED / PROVIDER_CHANGED / RISK_CONTROL
    /// 重试没有意义。
    pub fn retryable(self) -> bool {
        matches!(self, Self::RateLimited | Self::Network | Self::Timeout)
    }
}

/// 网盘适配器的结构化错误。
///
/// `message` 只放短文案；不要塞响应正文或请求头，夸克的响应可能回显
/// 与 Cookie 有关的字段（见 [`sanitize_detail`]）。
#[derive(Clone, Debug)]
pub struct CloudError {
    kind: CloudErrorKind,
    message: String,
    retryable: bool,
    status: Option<u16>,
    api_code: Option<i64>,
}

impl CloudError {
    pub fn new(kind: CloudErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
            retryable: kind.retryable(),
            status: None,
            api_code: None,
        }
    }

    pub fn retryable(mut self) -> Self {
        self.retryable = true;
        self
    }

    pub fn with_status(mut self, status: u16) -> Self {
        self.status = Some(status);
        self
    }

    pub fn with_api_code(mut self, code: i64) -> Self {
        self.api_code = Some(code);
        self
    }

    pub fn kind(&self) -> CloudErrorKind {
        self.kind
    }

    /// 稳定错误码，见 [`CloudErrorKind::code`]。
    pub fn code(&self) -> &'static str {
        self.kind.code()
    }

    pub fn message(&self) -> &str {
        &self.message
    }

    pub fn is_retryable(&self) -> bool {
        self.retryable
    }

    pub fn status(&self) -> Option<u16> {
        self.status
    }

    pub fn api_code(&self) -> Option<i64> {
        self.api_code
    }

    pub(crate) fn invalid_input(field: &str) -> Self {
        Self::new(CloudErrorKind::InvalidInput, format!("参数无效：{field}"))
    }

    pub(crate) fn needs_auth() -> Self {
        Self::new(
            CloudErrorKind::AuthExpired,
            "夸克未登录或登录已失效，请先扫码登录",
        )
    }
}

impl std::fmt::Display for CloudError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.code(), self.message)
    }
}

impl std::error::Error for CloudError {}

pub type CloudResult<T> = Result<T, CloudError>;

/// 把远端文案压成一行、限长，并在疑似包含凭据时整体隐藏。
///
/// 夸克的错误里偶尔会回显请求参数；Cookie / service ticket 绝不能进日志或界面。
pub(crate) fn sanitize_detail(raw: &str, limit: usize) -> String {
    let flat: String = raw
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect();
    let flat = flat.trim();
    let lower = flat.to_ascii_lowercase();
    let sensitive = [
        "__pus",
        "__puus",
        "ctoken",
        "service_ticket",
        "cookie:",
        "authorization:",
        "set-cookie",
        "access_token",
        "refresh_token",
    ];
    if sensitive.iter().any(|needle| lower.contains(needle)) {
        return "响应包含凭据字段，已隐藏".to_owned();
    }
    let mut out: String = flat.chars().take(limit).collect();
    if flat.chars().count() > limit {
        out.push('…');
    }
    out
}

/// 令牌桶限速器：`rate_per_sec <= 0` 表示关闭（测试用）。
///
/// 锁只保护桶状态，等待在锁外 `sleep`，符合「持锁不做 I/O」。
pub struct RateLimiter {
    rate_per_sec: f64,
    burst: f64,
    bucket: Mutex<Bucket>,
}

struct Bucket {
    tokens: f64,
    last: Instant,
}

impl std::fmt::Debug for RateLimiter {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RateLimiter")
            .field("rate_per_sec", &self.rate_per_sec)
            .field("burst", &self.burst)
            .finish_non_exhaustive()
    }
}

impl RateLimiter {
    pub fn new(rate_per_sec: f64, burst: f64) -> Self {
        let rate = if rate_per_sec.is_finite() {
            rate_per_sec.max(0.0)
        } else {
            0.0
        };
        let burst = if burst.is_finite() { burst.max(1.0) } else { 1.0 };
        Self {
            rate_per_sec: rate,
            burst,
            bucket: Mutex::new(Bucket {
                tokens: burst,
                last: Instant::now(),
            }),
        }
    }

    /// 关闭限速：单元测试与本地 mock 用。
    pub fn unlimited() -> Self {
        Self {
            rate_per_sec: 0.0,
            burst: 1.0,
            bucket: Mutex::new(Bucket {
                tokens: 1.0,
                last: Instant::now(),
            }),
        }
    }

    /// 取一个令牌；不够就睡到够为止。
    pub fn acquire(&self) {
        if self.rate_per_sec <= 0.0 {
            return;
        }
        loop {
            let wait = {
                let mut bucket = match self.bucket.lock() {
                    Ok(guard) => guard,
                    Err(poisoned) => poisoned.into_inner(),
                };
                let now = Instant::now();
                let elapsed = now
                    .checked_duration_since(bucket.last)
                    .unwrap_or_default()
                    .as_secs_f64();
                bucket.tokens = (bucket.tokens + elapsed * self.rate_per_sec).min(self.burst);
                bucket.last = now;
                if bucket.tokens >= 1.0 {
                    bucket.tokens -= 1.0;
                    return;
                }
                (1.0 - bucket.tokens) / self.rate_per_sec
            };
            std::thread::sleep(Duration::from_secs_f64(wait.max(0.001)));
        }
    }

    /// 被限流后主动冷却一段时间。
    pub fn penalize(&self, duration: Duration) {
        if self.rate_per_sec <= 0.0 {
            return;
        }
        let mut bucket = match self.bucket.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        bucket.tokens = bucket.tokens.min(0.0);
        bucket.last = Instant::now() + duration;
    }
}

/// 进程级共享限速器：2 请求/秒、突发 4。
///
/// 社区经验值（调研 §4.3），不是夸克官方数字；所有夸克客户端共用，
/// 避免三端各自开会话时把请求叠起来。
pub(crate) fn default_limiter() -> Arc<RateLimiter> {
    static GLOBAL: LazyLock<Arc<RateLimiter>> =
        LazyLock::new(|| Arc::new(RateLimiter::new(2.0, 4.0)));
    GLOBAL.clone()
}

/// 重试策略：只对 429 / 5xx / 网络错误退避。
#[derive(Clone, Debug)]
pub struct RetryPolicy {
    pub max_attempts: u32,
    pub base_delay: Duration,
    pub max_delay: Duration,
}

impl Default for RetryPolicy {
    fn default() -> Self {
        Self {
            max_attempts: 3,
            base_delay: Duration::from_secs(1),
            max_delay: Duration::from_secs(4),
        }
    }
}

impl RetryPolicy {
    pub(crate) fn delay(&self, attempt: u32) -> Duration {
        let exponent = attempt.saturating_sub(1).min(5);
        let factor = 1u32 << exponent;
        (self.base_delay * factor).min(self.max_delay)
    }
}

/// 读取响应体，超过 `limit` 直接报错。
///
/// 先看 `Content-Length`，再 `take(limit + 1)`，两头都限制，避免无上限分配。
pub(crate) fn read_limited(
    response: reqwest::blocking::Response,
    limit: usize,
) -> CloudResult<Vec<u8>> {
    if let Some(length) = response.content_length() {
        if length > limit as u64 {
            return Err(too_large(limit));
        }
    }
    let mut bytes = Vec::with_capacity(limit.min(64 * 1024));
    response
        .take(limit as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| CloudError::new(CloudErrorKind::Network, "读取夸克响应失败"))?;
    if bytes.len() > limit {
        return Err(too_large(limit));
    }
    Ok(bytes)
}

pub(crate) fn too_large(limit: usize) -> CloudError {
    CloudError::new(
        CloudErrorKind::TooLarge,
        format!("夸克响应超过 {limit} 字节上限"),
    )
}

pub(crate) fn network_error(error: &reqwest::Error) -> CloudError {
    if error.is_timeout() {
        return CloudError::new(CloudErrorKind::Timeout, "夸克请求超时");
    }
    // 不把 URL 拼进错误：登录接口的 query 里有 service ticket。
    CloudError::new(CloudErrorKind::Network, "无法连接夸克接口")
}

pub(crate) fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|value| value.as_secs())
        .unwrap_or(0)
}

// —— JSON 取值助手：同一字段经常在 string / number 之间摆动。 ——

pub(crate) fn json_u64(value: Option<&serde_json::Value>) -> Option<u64> {
    let value = value?;
    match value {
        serde_json::Value::Number(number) => number.as_u64(),
        serde_json::Value::String(text) => text.trim().parse().ok(),
        _ => None,
    }
}

pub(crate) fn json_i64(value: Option<&serde_json::Value>) -> Option<i64> {
    let value = value?;
    match value {
        serde_json::Value::Number(number) => number.as_i64(),
        serde_json::Value::String(text) => text.trim().parse().ok(),
        _ => None,
    }
}

/// `success` / `is_vip` 之类：bool、0/1 数字、"0"/"1" 字符串都认。
pub(crate) fn json_bool(value: Option<&serde_json::Value>) -> Option<bool> {
    let value = value?;
    match value {
        serde_json::Value::Bool(flag) => Some(*flag),
        serde_json::Value::Number(number) => match number.as_i64() {
            Some(0) => Some(false),
            Some(1) => Some(true),
            _ => None,
        },
        serde_json::Value::String(text) => match text.trim() {
            "0" | "" | "false" => Some(false),
            "1" | "true" => Some(true),
            _ => None,
        },
        _ => None,
    }
}

pub(crate) fn json_str(value: Option<&serde_json::Value>) -> Option<&str> {
    value.and_then(serde_json::Value::as_str)
}

/// 把标量转成字符串（保留大整数精度：number 走 i64/u64，不走 f64）。
pub(crate) fn json_scalar(value: Option<&serde_json::Value>) -> Option<String> {
    let value = value?;
    match value {
        serde_json::Value::String(text) => Some(text.clone()),
        serde_json::Value::Number(number) => Some(number.to_string()),
        serde_json::Value::Bool(flag) => Some(flag.to_string()),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn error_codes_are_stable() {
        assert_eq!(CloudErrorKind::AuthExpired.code(), "AUTH_EXPIRED");
        assert_eq!(CloudErrorKind::RateLimited.code(), "RATE_LIMITED");
        assert_eq!(CloudErrorKind::ProviderChanged.code(), "PROVIDER_CHANGED");
        assert!(!CloudErrorKind::AuthExpired.retryable());
        assert!(!CloudErrorKind::RiskControl.retryable());
        assert!(CloudErrorKind::Timeout.retryable());
    }

    #[test]
    fn sanitize_hides_credential_like_text() {
        assert_eq!(
            sanitize_detail("bad cookie __puus=abcdef; ctoken=xyz", 80),
            "响应包含凭据字段，已隐藏"
        );
        assert_eq!(
            sanitize_detail("service_ticket=abc", 80),
            "响应包含凭据字段，已隐藏"
        );
        assert_eq!(sanitize_detail("line\ntwo", 80), "line two");
        assert_eq!(sanitize_detail("abcdef", 3), "abc…");
        assert_eq!(sanitize_detail("ok", 80), "ok");
    }

    #[test]
    fn unlimited_limiter_does_not_block() {
        let limiter = RateLimiter::unlimited();
        let start = Instant::now();
        for _ in 0..100 {
            limiter.acquire();
        }
        assert!(start.elapsed() < Duration::from_millis(200));
    }

    #[test]
    fn retry_delay_backs_off_and_caps() {
        let policy = RetryPolicy {
            max_attempts: 4,
            base_delay: Duration::from_millis(10),
            max_delay: Duration::from_millis(25),
        };
        assert_eq!(policy.delay(1), Duration::from_millis(10));
        assert_eq!(policy.delay(2), Duration::from_millis(20));
        assert_eq!(policy.delay(3), Duration::from_millis(25));
        assert_eq!(policy.delay(4), Duration::from_millis(25));
    }

    #[test]
    fn json_helpers_accept_string_and_number() {
        assert_eq!(json_i64(Some(&serde_json::json!("12"))), Some(12));
        assert_eq!(json_u64(Some(&serde_json::json!(12))), Some(12));
        assert_eq!(json_bool(Some(&serde_json::json!("1"))), Some(true));
        assert_eq!(json_bool(Some(&serde_json::json!(0))), Some(false));
        assert_eq!(
            json_scalar(Some(&serde_json::json!(12345678901234i64))),
            Some("12345678901234".to_owned())
        );
    }
}
