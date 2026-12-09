//! Plex 媒体服务器适配器。
//!
//! 鉴权分两条路：
//! - **网页登录**（推荐）：[`login`] 走 Plex 官方 PIN 流程，[`auth`] 管设备密钥与
//!   令牌交换，[`discovery`] 列出账号可见的服务器。三端 UI 都接这条。
//! - **手填令牌**：[`routes`] 直接用用户填的 PMS 地址与 X-Plex-Token。
//!
//! 请求经 [`routes`] 校验服务器与鉴权，条目映射在 [`mapping`]，播放地址由
//! [`playback`] 解析。

pub(crate) mod auth;
pub(crate) mod discovery;
pub(crate) mod error;
pub(crate) mod features;
pub(crate) mod home;
pub(crate) mod login;
pub(crate) mod mapping;
pub(crate) mod markers;
pub(crate) mod playback;
pub(crate) mod routes;
pub(crate) mod timeline;
pub(crate) mod types;

#[cfg(test)]
mod adapter_tests;
