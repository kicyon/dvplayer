//! 网盘凭据：三端安全存储里那串不透明 JSON 的核心侧格式。
//!
//! 内容只有 Cookie 与展示用账号信息；`Debug` 不输出 Cookie，`Drop` 清零。

use serde::{Deserialize, Serialize};
use zeroize::Zeroize;

use crate::cloud::{CloudError, CloudErrorKind, CloudResult};

fn default_version() -> u32 {
    1
}

/// 凭据文件格式。三端只透传，不解释字段。
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CredentialFile {
    #[serde(default = "default_version")]
    pub v: u32,
    /// `p115` / `quark`。换了类型不能继续用旧凭据。
    pub kind: String,
    /// 完整 `Cookie` 请求头的值。
    pub cookie: String,
    #[serde(default)]
    pub account: String,
    #[serde(default)]
    pub user_id: String,
    /// 115 扫码时选择的登录端（`alipaymini` / `web` …）；夸克为空。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub app: String,
    #[serde(default)]
    pub saved_at: u64,
}

impl CredentialFile {
    pub fn new(
        kind: &str,
        cookie: String,
        account: String,
        user_id: String,
        app: String,
    ) -> Self {
        Self {
            v: 1,
            kind: kind.to_owned(),
            cookie,
            account,
            user_id,
            app,
            saved_at: crate::cloud::now_secs(),
        }
    }

    /// 三端把安全存储里的字符串原样传回来。
    pub fn parse(raw: &str) -> CloudResult<Self> {
        let text = raw.trim();
        if text.is_empty() {
            return Err(CloudError::new(
                CloudErrorKind::AuthExpired,
                "还没有登录网盘，请先扫码或粘贴 Cookie",
            ));
        }
        let mut value: Self = serde_json::from_str(text).map_err(|_| {
            CloudError::new(
                CloudErrorKind::InvalidInput,
                "网盘凭据格式无法识别，请重新登录",
            )
        })?;
        if value.cookie.trim().is_empty() {
            value.cookie.zeroize();
            return Err(CloudError::new(
                CloudErrorKind::AuthExpired,
                "网盘凭据里没有 Cookie，请重新登录",
            ));
        }
        Ok(value)
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_default()
    }
}

impl Drop for CredentialFile {
    fn drop(&mut self) {
        self.cookie.zeroize();
    }
}

impl std::fmt::Debug for CredentialFile {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CredentialFile")
            .field("kind", &self.kind)
            .field("account", &self.account)
            .field("cookie_fields", &self.cookie.matches('=').count())
            .field("redacted", &true)
            .finish()
    }
}
