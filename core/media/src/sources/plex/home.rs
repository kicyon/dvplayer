//! Plex Home 切换的能力占位。
//!
//! Plex 官方文档只描述了自家 App 的 Home 在线切换与 PIN 要求，受限 / PIN
//! 保护成员的行为没有可验证的适配契约，因此本模块不实现切换，固定上报
//! `blocked`（`HOME_INTEROP_UNVERIFIED`）并返回不可用错误。
//!
//! 状态：有意先行合入的 v2 基础设施，当前未接线（never-used 警告属预期）。
//! 后续 PR 验证了契约再放开；在此之前请勿删除本模块。

use serde::Deserialize;
use serde_json::{json, Value};

use super::error::ApiError;
use super::error::validate_id;

const REASON: &str = "HOME_INTEROP_UNVERIFIED";
const DETAIL: &str = "Plex Home switching has not been verified for restricted and PIN-protected members";

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct SwitchRequest {
    account_slot_id: String,
    user_id: String,
    pin_ref: Option<String>,
}

impl SwitchRequest {
    pub(crate) fn validate(&self) -> Result<(), ApiError> {
        validate_id(&self.account_slot_id, 128, "payload.account_slot_id")?;
        validate_id(&self.user_id, 128, "payload.user_id")?;
        if let Some(pin_ref) = &self.pin_ref {
            validate_id(pin_ref, 512, "payload.pin_ref")?;
        }
        Ok(())
    }
}

// Plex documents online switching and PIN requirements for its apps, not a
// verified adapter contract: https://support.plex.tv/articles/203815766-what-is-plex-home/
pub(crate) fn feature() -> Value {
    json!({"state":"blocked","reason_code":REASON,"detail":DETAIL})
}

pub(crate) fn unsupported() -> ApiError {
    ApiError::new("UNSUPPORTED_CAPABILITY", DETAIL).with_detail("reason_code", json!(REASON))
}
