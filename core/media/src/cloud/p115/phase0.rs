//! Phase 0 实测辅助（`#[ignore]`，只在用户手动触发时运行）。
//!
//! 用法见 PR 报告：
//! ```text
//! DVPLAYER_115_QR_OUT=/Users/.../.omp/env/115-qr.svg \
//! DVPLAYER_115_COOKIE_OUT=/Users/.../.omp/env/115-cookie.local \
//! cargo test -p dvplayer-media --lib cloud::p115::phase0 -- --ignored --nocapture
//! ```
//!
//! 二维码写成 SVG（不引入图片编码依赖）；Cookie 只写用户指定的本地文件，
//! 不打印、不进日志。脚本不会自己找账号，也不会在报告里回显 Cookie。

use std::time::{Duration, Instant};

use qrcodegen::{QrCode, QrCodeEcc};

use super::{EntryFilter, LoginApp, P115, P115Options, P115Sort, QrStatus, Credential};

#[test]
#[ignore = "需要真实 115 账号扫码：设置 DVPLAYER_115_QR_OUT 后手动运行"]
fn phase0_qr_scan_list_and_play() {
    let qr_out = std::env::var("DVPLAYER_115_QR_OUT")
        .expect("设置 DVPLAYER_115_QR_OUT（二维码 SVG 输出路径）后再运行");
    let cookie_out = std::env::var("DVPLAYER_115_COOKIE_OUT").ok();
    let wait_seconds: u64 = std::env::var("DVPLAYER_115_QR_WAIT_SECS")
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or(180);

    let login_app = LoginApp::from_str(&std::env::var("DVPLAYER_115_LOGIN_APP").unwrap_or_default())
        .expect("DVPLAYER_115_LOGIN_APP 不是支持的登录端");
    let anonymous = P115::anonymous(P115Options::default()).expect("创建 115 匿名客户端");
    let session = anonymous
        .start_qr(login_app)
        .expect("创建 115 扫码会话");
    let svg = qr_svg(&session.url).expect("渲染二维码");
    std::fs::write(&qr_out, svg).expect("写二维码文件");
    println!(
        "二维码已写入 {qr_out}（登录端 {}，{} 秒内有效；等待手机扫码）",
        session.app_label, session.expires_in_seconds
    );

    let deadline = Instant::now() + Duration::from_secs(wait_seconds);
    loop {
        let state = anonymous
            .poll_qr(&session.uid, session.time, &session.sign)
            .expect("轮询扫码状态");
        match state.status {
            QrStatus::Confirmed => break,
            QrStatus::Expired | QrStatus::Canceled => {
                panic!("二维码已失效（{}），请重新运行", state.message);
            }
            QrStatus::Waiting | QrStatus::Scanned => {}
        }
        if Instant::now() >= deadline {
            panic!("等待扫码超时；二维码未确认（可调大 DVPLAYER_115_QR_WAIT_SECS）");
        }
        std::thread::sleep(Duration::from_millis(state.poll_after_ms));
    }

    let login = anonymous
        .exchange_qr(&session.uid, session.app)
        .expect("扫码确认后换 Cookie");
    if let Some(path) = cookie_out.as_deref() {
        std::fs::write(path, login.credential.cookie_header()).expect("写本地 Cookie 文件");
        restrict_permissions(path);
        println!("Cookie 已写入本地文件（不入库、不打印）");
    }

    let authenticated =
        P115::with_credential(login.credential, P115Options::default()).expect("创建登录客户端");
    let account = authenticated.check_login().expect("校验 115 登录态");
    println!("登录成功：{}（uid 已隐藏）", account.user_name);

    let page = authenticated
        .list_dir("0", 0, 20, P115Sort::UpdateTime, false, EntryFilter::All)
        .expect("列根目录");
    println!("根目录共 {} 项；本页 {} 项", page.total, page.entries.len());
    let Some(video) = page
        .entries
        .iter()
        .find(|entry| !entry.is_dir && !entry.pickcode.is_empty())
    else {
        println!("根目录没有可测试的视频，跳过取链");
        return;
    };
    let link = authenticated.play_url(&video.pickcode).expect("取播放直链");
    let host = url::Url::parse(&link.url)
        .ok()
        .and_then(|url| url.host_str().map(str::to_owned))
        .unwrap_or_default();
    println!(
        "取链成功：host={host}，headers={}，file_size={:?}，expires_in={:?}",
        link.headers.len(),
        link.file_size,
        link.expires_in_seconds
    );
}

fn qr_svg(content: &str) -> Option<String> {
    let code = QrCode::encode_text(content, QrCodeEcc::Medium).ok()?;
    let modules = code.size();
    let border = 4;
    let scale = 8;
    let dimension = (modules as u32 + (border as u32) * 2) * scale;
    let mut path = String::new();
    for y in 0..modules {
        for x in 0..modules {
            if code.get_module(x, y) {
                path.push_str(&format!(
                    "M{} {}h{scale}v{scale}h-{scale}z",
                    (x + border) * scale as i32,
                    (y + border) * scale as i32
                ));
            }
        }
    }
    Some(format!(
        r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {dimension} {dimension}" shape-rendering="crispEdges"><rect width="100%" height="100%" fill="#ffffff"/><path d="{path}" fill="#000000"/></svg>"##
    ))
}

fn restrict_permissions(path: &str) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }
    #[cfg(not(unix))]
    let _ = path;
}

#[test]
fn qr_svg_contains_modules() {
    let svg = qr_svg("https://115.com/scan/dg-fixture").expect("render");
    assert!(svg.starts_with("<svg"));
    assert!(svg.contains("<path d=\"M"));
    assert!(svg.contains("shape-rendering=\"crispEdges\""));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fixture_url_roundtrips_into_svg() {
        let svg = qr_svg("https://115.com/scan/dg-123").unwrap();
        assert!(svg.len() > 1000);
    }
}

#[test]
#[ignore = "Phase 0：用已保存的 Cookie 对指定 pickcode 取链并探测，不播放"]
fn phase0_probe_links_no_playback() {
    let cookie_path = std::env::var("DVPLAYER_115_COOKIE_IN").expect("DVPLAYER_115_COOKIE_IN");
    let picks = std::env::var("DVPLAYER_115_PICKCODES").expect("DVPLAYER_115_PICKCODES name=pickcode;...");
    let raw = std::fs::read_to_string(&cookie_path).expect("读 Cookie 文件");
    let credential = Credential::parse(&raw).expect("解析 Cookie");
    let mut options = P115Options::default();
    if let Ok(ua) = std::env::var("DVPLAYER_115_PLAY_UA") {
        options.play_user_agent = ua;
    }
    let client = P115::with_credential(credential, options).expect("创建客户端");
    match client.check_login() {
        Ok(account) => println!(
            "登录态：有效 uid_empty={} vip={}",
            account.user_id.is_empty(),
            account.is_vip
        ),
        Err(e) => println!(
            "登录态：无效 kind={:?} msg={}",
            e.kind(),
            e.to_string().chars().take(120).collect::<String>()
        ),
    }
    for item in picks.split(';').filter(|s| !s.trim().is_empty()) {
        let (name, pc) = item.split_once('=').expect("name=pickcode");
        println!("[{}]", name.trim());
        match client.play_url(pc.trim()) {
            Ok(link) => {
                let parsed = url::Url::parse(&link.url).ok();
                let host = parsed
                    .as_ref()
                    .and_then(|u| u.host_str())
                    .unwrap_or_default();
                let scheme = parsed.as_ref().map(url::Url::scheme).unwrap_or_default();
                let ext = parsed
                    .as_ref()
                    .and_then(|u| u.path().rsplit('.').next())
                    .unwrap_or_default()
                    .chars()
                    .take(6)
                    .collect::<String>();
                let f = parsed
                    .as_ref()
                    .and_then(|u| {
                        u.query_pairs()
                            .find(|(key, _)| key == "f")
                            .map(|(_, value)| value.to_string())
                    })
                    .unwrap_or_default();
                let qkeys: Vec<String> = parsed
                    .as_ref()
                    .map(|u| u.query_pairs().map(|(k, _)| k.to_string()).collect())
                    .unwrap_or_default();
                let names: Vec<String> = link.headers.iter().map(|h| h.name.clone()).collect();
                println!(
                    "  直链 host={host} scheme={scheme} ext={ext} f={f} query_keys={qkeys:?} size={:?} headers={names:?}",
                    link.file_size
                );
                // 只读 4 KB 前缀，绝不播放；分别记录不跟随/跟随重定向的结果。
                println!("  不跟随：{}", curl_probe(&link.url, &link.headers, false));
                println!("  跟随：  {}", curl_probe(&link.url, &link.headers, true));
            }
            Err(e) => println!(
                "  取链失败 kind={:?} msg={}",
                e.kind(),
                e.to_string().chars().take(120).collect::<String>()
            ),
        }
    }
}

/// 读 4 KB 前缀（`Range`）并报告状态/类型/字节数/文件头魔数。
/// `--max-filesize` 防止服务端忽略 Range 时把整部片下载下来。
fn curl_probe(url: &str, headers: &[crate::models::HttpHeader], follow: bool) -> String {
    let out_path = std::env::temp_dir().join(format!(
        "dv115-probe-{}-{}.bin",
        std::process::id(),
        u8::from(follow)
    ));
    let out = out_path.to_string_lossy().into_owned();
    let mut cmd = std::process::Command::new("curl");
    cmd.args([
        "-s",
        "-o",
        out.as_str(),
        "-r",
        "0-4095",
        "--max-time",
        "30",
        "--max-filesize",
        "65536",
        "-w",
        "http=%{http_code} type=%{content_type} bytes=%{size_download} redirects=%{num_redirects}",
    ]);
    if follow {
        cmd.args(["-L", "--max-redirs", "3"]);
    }
    for h in headers {
        cmd.arg("-H").arg(format!("{}: {}", h.name, h.value));
    }
    cmd.arg(url);
    let result = cmd.output();
    let head = std::fs::read(&out_path)
        .ok()
        .map(|bytes| {
            let slice = &bytes[..bytes.len().min(8)];
            let hex: Vec<String> = slice.iter().map(|b| format!("{b:02x}")).collect();
            let ascii: String = slice
                .iter()
                .map(|b| if b.is_ascii_graphic() { *b as char } else { '.' })
                .collect();
            format!("head={} |{}|", hex.join(" "), ascii)
        })
        .unwrap_or_else(|| "head=<empty>".into());
    let _ = std::fs::remove_file(&out_path);
    match result {
        Ok(o) => format!("{} {}", String::from_utf8_lossy(&o.stdout).trim(), head),
        Err(e) => format!("curl 失败 {e}"),
    }
}
