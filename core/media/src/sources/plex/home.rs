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
