//! 联网冒烟：真的向 plex.tv 申请一个 PIN，确认设备 JWT 那一步没写错。
//!
//! 只在 `DVPLAYER_LIVE_PLEX_PROBE=1` 时运行；默认跳过，CI 不会联网。
//! 走 FFI 而不是内部模块，因为那才是三端真正调用的路径。

use std::ffi::{CStr, CString};

fn take(ptr: *mut std::os::raw::c_char) -> String {
    if ptr.is_null() {
        return String::new();
    }
    let text = unsafe { CStr::from_ptr(ptr) }.to_string_lossy().into_owned();
    dvplayer_media::ffi::dv_string_free(ptr);
    text
}

/// 默认忽略：`cargo test -- --ignored` 才会联网。
/// 用 `#[ignore]` 而不是「早返回」，否则默认运行会显示 passed，看不出它没验证。
#[test]
#[ignore = "network: needs DVPLAYER_LIVE_PLEX_PROBE=1 and cargo test -- --ignored"]
fn live_pin_start_returns_official_auth_url() {

    let config = CString::new(r#"{"deviceName":"DVPlayer Probe"}"#).unwrap();
    let reply = take(dvplayer_media::ffi::dv_plex_login_start(config.as_ptr()));
    assert!(!reply.is_empty(), "core returned nothing");
    let parsed: serde_json::Value = serde_json::from_str(&reply).expect("reply is JSON");

    assert_eq!(parsed["ok"], true, "pin request failed: {reply}");
    let url = parsed["data"]["authUrl"].as_str().expect("authUrl present");
    assert!(url.starts_with("https://app.plex.tv/auth"), "unexpected url: {url}");
    let session = parsed["data"]["session"].as_str().expect("session present");
    assert!(!session.is_empty());

    // 刚申请完还没人授权，必须是 awaiting_user，不能是 authorized。
    let session_c = CString::new(session).unwrap();
    let poll = take(dvplayer_media::ffi::dv_plex_login_poll(session_c.as_ptr()));
    let poll: serde_json::Value = serde_json::from_str(&poll).expect("poll is JSON");
    assert_eq!(poll["ok"], true, "poll failed");
    assert_eq!(poll["data"]["phase"], "awaiting_user", "unexpected phase");

    // 收尾：丢掉会话，不留后台轮询。
    take(dvplayer_media::ffi::dv_plex_login_cancel(session_c.as_ptr()));
}
