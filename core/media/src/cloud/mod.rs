//! 网盘（cloud drive）适配器。
//!
//! 第一阶段只做 115 Web 接口的纯 Rust 核心：扫码 / 粘贴 Cookie 登录、登录态校验、
//! 目录列举、播放直链。FFI、源注册和三端 UI 在后续 PR（等 #28 合并后），所以本模块
//! 不碰 `sources` / `hub` / `ffi` 的运行时状态。
//!
//! 目录规划按调研文档 `.omp/research/cloud-drive-115-quark.md` §5.2：夸克在
//! 同级的 `cloud/quark/`，与 `p115` 共享本文件的错误分类、限速、JSON 边界与
//! 测试 mock（PR #31 评审修复：公共部分已从夸克分支提升到本文件）。

pub mod p115;
pub mod quark;
pub mod source;

#[cfg(test)]
pub(crate) mod test_http;

use std::io::Read;
use std::sync::{Arc, LazyLock, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

/// 机器可读的错误类别。界面按 [`CloudError::code`] 决定文案与是否重试，
/// 不解析 message（与 Plex 适配器的约定一致）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CloudErrorKind {
    /// Cookie 失效、被其它设备踢下线、扫码会话过期。
    AuthExpired,
    /// 115 限流 / 风控频控。可以稍后重试，但不要立刻重打。
    RateLimited,
    /// 115 的风控拦截（人机校验、异常流量）。重试通常无效。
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
    /// 调用方参数错误（空 pickcode、未知操作等）。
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

    /// 默认是否值得原样重试。AUTH_EXPIRED / PROVIDER_CHANGED 重试没有意义。
    pub fn retryable(self) -> bool {
        matches!(self, Self::RateLimited | Self::Network | Self::Timeout)
    }
}

/// 网盘适配器的结构化错误。
///
/// 注意：`message` 只放短文案；不要塞响应正文或请求头，115 的响应里可能带
/// 凭据字段（见 [`sanitize_detail`]）。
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
            "网盘未登录或登录已失效，请先扫码登录",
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
/// 115 / 夸克的错误里偶尔会回显请求参数；Cookie / Authorization 绝不能进
/// 日志或界面。词表是两家接口字段的并集（115 的 `seid=` 等 + 夸克的
/// `__pus` / `__puus` / `ctoken` / `service_ticket`）。
pub(crate) fn sanitize_detail(raw: &str, limit: usize) -> String {
    let flat: String = raw
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect();
    let flat = flat.trim();
    let lower = flat.to_ascii_lowercase();
    let sensitive = [
        "seid=",
        "uid=",
        "cid=",
        "kid=",
        "cookie:",
        "authorization:",
        "access_token",
        "refresh_token",
        "set-cookie",
        "__pus",
        "__puus",
        "ctoken",
        "service_ticket",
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
    /// [`RateLimiter::penalize`] 设置的冷却截止时刻：在此之前 [`RateLimiter::acquire`]
    /// 不消耗令牌。与 `last`（令牌补充基准）分开记录，避免冷却被普通 acquire 抹掉。
    cooldown_until: Option<Instant>,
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
                cooldown_until: None,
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
                cooldown_until: None,
            }),
        }
    }

    /// 取一个令牌；不够就睡到够为止。
    ///
    /// 处于 [`Self::penalize`] 冷却期内时不消耗令牌，只睡到冷却结束；冷却期间
    /// 令牌仍按正常速率补充，冷却结束后按速率恢复。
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
                let cooldown_left = match bucket.cooldown_until {
                    Some(until) if now < until => until.saturating_duration_since(now),
                    _ => Duration::ZERO,
                };
                if cooldown_left.is_zero() {
                    bucket.cooldown_until = None;
                    if bucket.tokens >= 1.0 {
                        bucket.tokens -= 1.0;
                        return;
                    }
                }
                // 等待时长取「下一个令牌的等待」与「冷却剩余」的较大者。
                ((1.0 - bucket.tokens) / self.rate_per_sec).max(cooldown_left.as_secs_f64())
            };
            std::thread::sleep(Duration::from_secs_f64(wait.max(0.001)));
        }
    }

    /// 被 115 限流后主动冷却一段时间。
    ///
    /// 令牌清零并记录冷却截止：冷却期内 [`Self::acquire`] 不消耗令牌；
    /// 重复 penalize 取更晚的截止，不会缩短正在生效的冷却。
    pub fn penalize(&self, duration: Duration) {
        if self.rate_per_sec <= 0.0 {
            return;
        }
        let mut bucket = match self.bucket.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        bucket.tokens = bucket.tokens.min(0.0);
        let until = Instant::now() + duration;
        bucket.cooldown_until = Some(match bucket.cooldown_until {
            Some(previous) => previous.max(until),
            None => until,
        });
    }
}

/// 进程级共享限速器：2 请求/秒、突发 4。
///
/// 社区经验值（调研 §3.3），不是 115 官方数字；所有 115 客户端共用，
/// 避免三端各自开一个会话时把请求叠起来。
pub(crate) fn default_limiter() -> Arc<RateLimiter> {
    static GLOBAL: LazyLock<Arc<RateLimiter>> =
        LazyLock::new(|| Arc::new(RateLimiter::new(2.0, 4.0)));
    GLOBAL.clone()
}

/// 重试策略：只对 5xx / 429 / 网络错误退避。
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
        .map_err(|_| CloudError::new(CloudErrorKind::Network, "读取 115 响应失败"))?;
    if bytes.len() > limit {
        return Err(too_large(limit));
    }
    Ok(bytes)
}

pub(crate) fn too_large(limit: usize) -> CloudError {
    CloudError::new(
        CloudErrorKind::TooLarge,
        format!("网盘响应超过 {} 字节上限", limit),
    )
}

/// 有界排空 429/5xx 的响应体。
///
/// 无界的 `response.bytes()` 与模块「响应大小上限」的约定不一致：这里最多读
/// `limit` 字节——正文在上限内会读完（连接可干净地还给连接池），超过上限就
/// 立即停手并让连接废弃。上限复用各客户端配置的 `max_json_bytes`（默认 8MB）：
/// 错误正文通常只有几百字节，8MB 永远不会截断真实错误页，同时把最坏情况的
/// 内存占用压在上限内。115 与夸克的 `send` / `execute` 重试环共用。
pub(crate) fn drain_bounded(response: &mut reqwest::blocking::Response, limit: usize) {
    let mut sink = std::io::sink();
    let _ = std::io::copy(&mut response.take(limit as u64 + 1), &mut sink);
}

pub(crate) fn network_error(error: &reqwest::Error) -> CloudError {
    if error.is_timeout() {
        return CloudError::new(CloudErrorKind::Timeout, "网盘请求超时");
    }
    // 不把 URL 拼进错误：部分 115 接口的 query 里带会话参数。
    CloudError::new(CloudErrorKind::Network, "无法连接网盘接口")
}

pub(crate) fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|value| value.as_secs())
        .unwrap_or(0)
}

// —— JSON 取值助手：115 同一字段经常在 string / number 之间摆动。 ——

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

/// `state` / `is_vip` 之类：bool、0/1 数字、"0"/"1" 字符串都认。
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
    use super::test_http::{MockServer, Reply};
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
            sanitize_detail("bad cookie UID=1; SEID=abcdef", 80),
            "响应包含凭据字段，已隐藏"
        );
        // 夸克侧凭据词（原 quark/error.rs 词表，合并进共享实现后逐一保留）。
        assert_eq!(
            sanitize_detail("bad cookie __puus=abcdef; __pus=abcdef", 80),
            "响应包含凭据字段，已隐藏"
        );
        assert_eq!(
            sanitize_detail("service_ticket=abc", 80),
            "响应包含凭据字段，已隐藏"
        );
        assert_eq!(
            sanitize_detail("leak ctoken=abc", 80),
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
    fn penalize_blocks_acquire_for_the_cooldown() {
        // 回归测试：冷却截止曾写在 `last` 里被下一次 acquire 覆盖，penalize(3s)
        // 实际只压住 ~0.5s。这里要求下一次 acquire 实打实被压住冷却时长。
        let limiter = RateLimiter::new(2.0, 4.0);
        limiter.penalize(Duration::from_secs(3));
        let start = Instant::now();
        limiter.acquire();
        let held = start.elapsed();
        assert!(
            held >= Duration::from_millis(2_500),
            "penalize 冷却未生效：仅压住 {held:?}"
        );
        assert!(
            held <= Duration::from_secs(8),
            "penalize 冷却超出预期：压住 {held:?}"
        );
    }

    #[test]
    fn tokens_recover_at_rate_after_cooldown() {
        // 20/秒、突发 4：200ms 冷却足够把令牌补回突发；冷却结束后前 4 个
        // 立即通过，第 5 个要等 ~50ms 补一个新令牌。
        let limiter = RateLimiter::new(20.0, 4.0);
        limiter.penalize(Duration::from_millis(200));
        std::thread::sleep(Duration::from_millis(250));
        let start = Instant::now();
        for _ in 0..4 {
            limiter.acquire();
        }
        let burst = start.elapsed();
        assert!(
            burst < Duration::from_millis(150),
            "冷却结束后令牌应已恢复到突发：{burst:?}"
        );
        let start = Instant::now();
        limiter.acquire();
        let token = start.elapsed();
        assert!(
            token >= Duration::from_millis(30),
            "突发用尽后应按正常速率等待令牌：{token:?}"
        );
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

    #[test]
    fn drain_bounded_stops_at_limit() {
        // 直接断言排空上限：drain_bounded 之后恰好消费 limit+1 字节，
        // 剩余正文仍可读（无界的 response.bytes() 会吃光整个正文）。
        let server = MockServer::start(vec![Reply::text(200, &"x".repeat(64 * 1024))]);
        let client = reqwest::blocking::Client::new();
        let mut response = client.get(server.base()).send().unwrap();
        drain_bounded(&mut response, 1024);
        let mut rest = Vec::new();
        response.read_to_end(&mut rest).unwrap();
        assert_eq!(rest.len(), 64 * 1024 - 1025);
    }
}
