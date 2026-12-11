//! Plex 适配器内部共用的轻量类型。
//!
//! 从 v2 的 `source_session` 取来 Plex 真正用到的那部分：`MediaRef` 用来
//! 标明一次播放属于哪个源 / 哪个账号 / 哪个条目，`validate` 挡住畸形 id。
//!
//! 状态：随 v2 基础设施有意先行合入。目前只被同样未接线的 features /
//! markers / timeline 使用（never-used 警告属预期）；后续 PR 接线它们时
//! 直接复用这里的类型，不要另引入第二份。

use super::error::{validate_id, ApiError};

#[derive(Clone, Debug, Eq, PartialEq, serde::Serialize)]
pub(crate) struct MediaRef {
    pub source_id: String,
    pub principal_id: String,
    pub item_id: String,
}

impl MediaRef {
    pub(crate) fn validate(&self) -> Result<(), ApiError> {
        validate_id(&self.source_id, 512, "payload.media_ref.source_id")?;
        validate_id(&self.principal_id, 512, "payload.media_ref.principal_id")?;
        validate_id(&self.item_id, 2048, "payload.media_ref.item_id")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_each_component() {
        let ok = MediaRef {
            source_id: "src-1".into(),
            principal_id: "p".into(),
            item_id: "123".into(),
        };
        assert!(ok.validate().is_ok());

        let bad = MediaRef {
            source_id: String::new(),
            principal_id: "p".into(),
            item_id: "123".into(),
        };
        assert!(bad.validate().is_err());
    }
}
