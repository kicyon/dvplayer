//! 网盘媒体源接入层。
//!
//! `cloud/p115` 与 `cloud/quark` 只提供协议客户端；这里把它们适配成
//! `MediaSource`，并放扫码登录会话、凭据格式与本地进度。

mod adapter;
mod credential;
mod login;
mod progress;

pub use adapter::{create, CloudKind, CloudSource};
pub(crate) use adapter::{
    catalog_account, catalog_account_for, catalog_page, catalog_sidecar, CloudScanSession,
};
pub use credential::CredentialFile;
pub use login::{
    cancel, poll, start, CloudAccount, LoginAppView, PollView, QrView, StartView,
};
