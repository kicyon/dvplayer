//! Plex 媒体服务器适配器。
//!
//! 认证走 Plex 2025 起的设备 JWT（[`auth`]），服务器发现走 [`discovery`]，
//! 请求经 [`routes`] 的多线路选择与鉴权头，条目映射在 [`mapping`]，
//! 播放地址由 [`playback`] 解析。其余模块是各自的 Plex 侧能力。

pub(crate) mod auth;
pub(crate) mod discovery;
pub(crate) mod error;
pub(crate) mod features;
pub(crate) mod home;
pub(crate) mod mapping;
pub(crate) mod markers;
pub(crate) mod playback;
pub(crate) mod routes;
pub(crate) mod timeline;
pub(crate) mod types;
