//! Plex 适配器的结构化错误。
//!
//! 从 v2 的 `api_v2::ApiError` 精简而来：只保留 Plex 实际用到的构造器与
//! 到 [`MediaError::Provider`] 的桥接。`code` 是机器可读的，界面按它决定
//! 提示文案，不靠解析 message。

use serde_json::{Map, Value};

use crate::error::MediaError;

#[derive(Clone, Debug, serde::Serialize)]
pub(crate) struct ApiError {
    pub(crate) code: &'static str,
    message: &'static str,
    retryable: bool,
    details: Map<String, Value>,
}

impl ApiError {
    pub(crate) fn new(code: &'static str, message: &'static str) -> Self {
        Self { code, message, retryable: false, details: Map::new() }
    }

    pub(crate) fn invalid(field: &'static str) -> Self {
        let mut error = Self::new("INVALID_ARGUMENT", "Invalid request field");
        error.details.insert("field".into(), Value::from(field));
        error
    }

    pub(crate) fn internal() -> Self {
        Self::new("INTERNAL", "Unexpected core failure")
    }

    pub(crate) fn retryable(mut self) -> Self {
        self.retryable = true;
        self
    }

    pub(crate) fn with_detail(mut self, key: &'static str, value: Value) -> Self {
        self.details.insert(key.to_owned(), value);
        self
    }

    /// 面向界面的错误文本。`message` 私有，FFI 层要靠它输出 `error` 字段。
    pub(crate) fn message(&self) -> &'static str { self.message }

    pub(crate) fn is_retryable(&self) -> bool { self.retryable }

    pub(crate) fn into_media(self) -> MediaError {
        MediaError::Provider {
            code: self.code,
            message: self.message,
            retryable: self.retryable,
        }
    }
}

impl From<ApiError> for MediaError {
    fn from(error: ApiError) -> Self {
        error.into_media()
    }
}

/// 把适配器底层（`Routes` / `mapping`）抛出的 [`MediaError`] 归一成结构化错误。
///
/// 从 v2 的 `source_session::provider_error` 抄来：Plex 的各个调用点都用
/// `.map_err(provider_error)` 把网络 / 解析失败转成带 code 的形式，
/// 界面按 code 决定「重试」「重新登录」还是「找不到」。
pub(crate) fn provider_error(error: MediaError) -> ApiError {
    match error {
        MediaError::Http(error) if error.is_timeout() => {
            ApiError::new("TIMEOUT", "Media source did not respond in time").retryable()
        }
        MediaError::Http(error) if error.is_connect() => {
            ApiError::new("NETWORK_UNAVAILABLE", "Media source is unreachable").retryable()
        }
        MediaError::Api { code: 401, .. } => {
            ApiError::new("NEEDS_AUTH", "Media source requires authentication")
        }
        MediaError::Api { code: 403, .. } => {
            ApiError::new("PERMISSION_DENIED", "Media source denied the request")
        }
        MediaError::Api { code: 404, .. } => {
            ApiError::new("NOT_FOUND", "Media source item was not found")
        }
        MediaError::Api { code: 429, .. } => {
            ApiError::new("RATE_LIMITED", "Media source is rate limiting requests")
        }
        MediaError::Json(_) => {
            ApiError::new("PROVIDER_RESPONSE_INVALID", "Invalid response from media source")
        }
        MediaError::Provider { code, message, retryable } => {
            let error = ApiError::new(code, message);
            if retryable { error.retryable() } else { error }
        }
        _ => ApiError::new("PROVIDER_RESPONSE_INVALID", "Media source could not fulfill the request"),
    }
}

/// 载荷里的 id 校验：空、超长、带控制字符都拒绝。
///
/// 从 v2 的 `source_session::validate_id` 抄来，Plex 的 routes / markers /
/// timeline / watchlist 都靠它挡住拼接进 URL 的畸形 id。
pub(crate) fn validate_id(value: &str, limit: usize, field: &'static str) -> Result<(), ApiError> {
    if value.is_empty() || value.chars().take(limit + 1).count() > limit || value.chars().any(char::is_control) {
        Err(ApiError::invalid(field))
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_and_control_ids_are_rejected() {
        assert!(validate_id("", 10, "f").is_err());
        assert!(validate_id("a\nb", 10, "f").is_err());
        assert!(validate_id("01234567890", 10, "f").is_err());
        assert!(validate_id("ok-1", 10, "f").is_ok());
    }

    #[test]
    fn provider_error_keeps_the_machine_readable_code() {
        let error = ApiError::new("TIMEOUT", "timed out").retryable().into_media();
        match error {
            MediaError::Provider { code, retryable, .. } => {
                assert_eq!(code, "TIMEOUT");
                assert!(retryable);
            }
            other => panic!("unexpected: {other:?}"),
        }
    }
}
