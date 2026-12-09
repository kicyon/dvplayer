//! M3U / M3U8 / TXT 直播源解析。
//!
//! 纯函数：只接收字节和（可选的）订阅 URL（用于相对地址），不发请求、不写盘。
//! 规则参考原仓 `core/media/src/iptv/m3u.rs`，去掉了受管输入、取消令牌和诊断计数；
//! TXT（`分组,#genre#`）是原仓没有、本阶段按 PHASE3 要求补的格式。

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use url::Url;

use crate::models::HttpHeader;

/// 订阅正文上限：APTV 级别的源常见几 MB，20 MB 足够且能挡住误填的大文件。
pub const MAX_PLAYLIST_BYTES: usize = 20 * 1024 * 1024;
const MAX_LINE_BYTES: usize = 64 * 1024;
const MAX_CHANNELS: usize = 50_000;
const MAX_URL_BYTES: usize = 16 * 1024;
const MAX_FIELD_CHARS: usize = 512;
const MAX_GROUPS: usize = 8;
const MAX_HEADER_BYTES: usize = 4 * 1024;

/// 没有分组的频道统一落到这个名字；三端直接显示，不用各自再翻译一次。
pub const UNGROUPED: &str = "未分组";

/// 一个直播频道。
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Channel {
    /// 稳定 id：URL + 名称的摘要，刷新后收藏不丢。
    pub id: String,
    pub name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tvg_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tvg_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub logo: Option<String>,
    /// `group-title` 可以写多个（分号分隔），TXT 只有一个。
    pub groups: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub number: Option<String>,
    pub url: String,
    /// `#EXTVLCOPT` 带出来的频道级请求头（UA / Referer）。
    pub headers: Vec<HttpHeader>,
}

impl Channel {
    pub fn group_label(&self) -> &str {
        self.groups.first().map(String::as_str).unwrap_or(UNGROUPED)
    }
}

/// 解析结果。
#[derive(Clone, Debug, Default)]
pub struct ParsedPlaylist {
    pub channels: Vec<Channel>,
    /// M3U 头部 `url-tvg` / `x-tvg-url`（按出现顺序去重）。
    pub tvg_urls: Vec<String>,
}

/// 解析订阅正文。识别失败返回中文错误（不含订阅地址）。
pub fn parse(body: &[u8], base: Option<&Url>) -> Result<ParsedPlaylist, String> {
    if body.len() > MAX_PLAYLIST_BYTES {
        return Err("订阅文件超过 20 MB".into());
    }
    let body = body.strip_prefix(b"\xef\xbb\xbf").unwrap_or(body);
    let text = std::str::from_utf8(body).map_err(|_| "订阅内容不是 UTF-8 文本".to_string())?;
    let first = text
        .split('\n')
        .map(|line| line.trim())
        .find(|line| !line.is_empty())
        .unwrap_or("");
    if first.starts_with("#EXTM3U") {
        parse_m3u(text, base)
    } else {
        parse_txt(text, base)
    }
}

// —— M3U ——

fn parse_m3u(text: &str, base: Option<&Url>) -> Result<ParsedPlaylist, String> {
    let mut playlist = ParsedPlaylist::default();
    let mut seen = HashSet::new();
    let mut current: Option<Channel> = None;
    let mut default_groups: Vec<String> = Vec::new();

    for raw in text.split('\n') {
        let line = raw.trim_end_matches('\r');
        if line.len() > MAX_LINE_BYTES {
            continue;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let Some(rest) = trimmed.strip_prefix("#EXTM3U") {
            for (key, value) in parse_attributes(rest.trim()) {
                if key.eq_ignore_ascii_case("url-tvg") || key.eq_ignore_ascii_case("x-tvg-url") {
                    for candidate in value.split(',') {
                        let candidate = candidate.trim();
                        if playlist.tvg_urls.len() >= 8 {
                            break;
                        }
                        if let Some(url) = valid_http_url(candidate) {
                            if !playlist.tvg_urls.iter().any(|seen| seen == &url) {
                                playlist.tvg_urls.push(url);
                            }
                        }
                    }
                }
            }
            continue;
        }
        if let Some(rest) = trimmed.strip_prefix("#EXTINF:") {
            current = parse_extinf(rest, &default_groups, base);
            continue;
        }
        if let Some(rest) = trimmed.strip_prefix("#EXTGRP:") {
            default_groups = split_groups(rest);
            continue;
        }
        if let Some(rest) = trimmed.strip_prefix("#EXTVLCOPT:") {
            if let Some(channel) = current.as_mut() {
                if let Some(header) = parse_player_option(rest) {
                    set_header(&mut channel.headers, header);
                }
            }
            continue;
        }
        if trimmed.starts_with('#') {
            continue;
        }

        // 普通行：把上一条 EXTINF 收尾成频道。
        let Some(mut channel) = current.take() else {
            continue;
        };
        // 有的源用 `url|Header=Value` 这种扩展；竖线之后的头不可靠，忽略。
        let address = trimmed.split('|').next().unwrap_or(trimmed).trim();
        let Some(url) = resolve_media_url(address, base) else {
            continue;
        };
        channel.url = url;
        if channel.groups.is_empty() {
            channel.groups = default_groups.clone();
        }
        if channel.groups.is_empty() {
            channel.groups.push(UNGROUPED.to_owned());
        }
        finish_channel(&mut playlist.channels, &mut seen, channel);
        if playlist.channels.len() > MAX_CHANNELS {
            return Err("频道数量超过 50000".into());
        }
    }
    if playlist.channels.is_empty() {
        return Err("没有解析到频道，请检查订阅地址".into());
    }
    Ok(playlist)
}

fn parse_extinf(rest: &str, default_groups: &[String], base: Option<&Url>) -> Option<Channel> {
    // `-1 tvg-id="x" group-title="a",频道名`
    let (head, display) = split_name(rest);
    let head = head.trim();
    let attributes_text = head.split_once(char::is_whitespace).map(|(_, rest)| rest).unwrap_or("");
    let mut channel = Channel {
        groups: default_groups.to_vec(),
        ..Channel::default()
    };
    let mut group_title: Option<Vec<String>> = None;
    let mut media = false;
    for (key, value) in parse_attributes(attributes_text) {
        let value = value.trim();
        match key.as_str() {
            "tvg-id" => channel.tvg_id = clean(value),
            "tvg-name" => channel.tvg_name = clean(value),
            "tvg-logo" => {
                channel.logo = valid_http_url(value)
                    .or_else(|| base.and_then(|base| base.join(value).ok()).and_then(|url| valid_http_url(url.as_str())));
            }
            "group-title" => group_title = Some(split_groups(value)),
            "tvg-chno" | "channel-id" => channel.number = clean(value),
            "radio" | "media" => media = is_flag(value),
            _ => {}
        }
    }
    if media {
        // `media=1` 不是直播频道（点播条目）。
        return None;
    }
    if let Some(groups) = group_title {
        if !groups.is_empty() {
            channel.groups = groups;
        }
    }
    let name = clean(display).or_else(|| channel.tvg_name.clone());
    channel.name = name.filter(|name| !name.is_empty())?;
    Some(channel)
}

fn split_name(input: &str) -> (&str, &str) {
    let mut quoted = false;
    for (index, byte) in input.bytes().enumerate() {
        match byte {
            b'"' => quoted = !quoted,
            b',' if !quoted => return (&input[..index], &input[index + 1..]),
            _ => {}
        }
    }
    (input, "")
}

fn parse_attributes(input: &str) -> Vec<(String, String)> {
    let bytes = input.as_bytes();
    let mut index = 0usize;
    let mut attributes = Vec::new();
    while index < bytes.len() && attributes.len() < 64 {
        while index < bytes.len() && bytes[index].is_ascii_whitespace() {
            index += 1;
        }
        if index >= bytes.len() {
            break;
        }
        let key_start = index;
        while index < bytes.len() && bytes[index] != b'=' && !bytes[index].is_ascii_whitespace() {
            index += 1;
        }
        if index >= bytes.len() || bytes[index] != b'=' {
            break;
        }
        let key = input[key_start..index].to_ascii_lowercase();
        index += 1;
        while index < bytes.len() && bytes[index] == b' ' {
            index += 1;
        }
        let value = if index < bytes.len() && bytes[index] == b'"' {
            index += 1;
            let value_start = index;
            while index < bytes.len() && bytes[index] != b'"' {
                index += 1;
            }
            let value = &input[value_start..index.min(bytes.len())];
            index = (index + 1).min(bytes.len());
            value
        } else {
            let value_start = index;
            while index < bytes.len() && !bytes[index].is_ascii_whitespace() {
                index += 1;
            }
            &input[value_start..index]
        };
        attributes.push((key, value.to_owned()));
    }
    attributes
}

fn split_groups(value: &str) -> Vec<String> {
    value
        .split(';')
        .map(str::trim)
        .filter(|group| !group.is_empty())
        .take(MAX_GROUPS)
        .map(|group| truncate_chars(group, 128))
        .collect()
}

fn parse_player_option(value: &str) -> Option<HttpHeader> {
    let (key, value) = value.split_once('=')?;
    let name = match key.trim().to_ascii_lowercase().as_str() {
        "http-user-agent" => "User-Agent",
        "http-referrer" | "http-referer" => "Referer",
        _ => return None,
    };
    let value = value.trim();
    if value.is_empty() || value.len() > MAX_HEADER_BYTES || value.chars().any(char::is_control) {
        return None;
    }
    Some(HttpHeader { name: name.to_owned(), value: value.to_owned() })
}

fn set_header(headers: &mut Vec<HttpHeader>, header: HttpHeader) {
    if let Some(existing) = headers
        .iter_mut()
        .find(|known| known.name.eq_ignore_ascii_case(&header.name))
    {
        *existing = header;
    } else if headers.len() < 8 {
        headers.push(header);
    }
}

fn finish_channel(
    channels: &mut Vec<Channel>,
    seen: &mut HashSet<String>,
    mut channel: Channel,
) {
    channel.name = truncate_chars(channel.name.trim(), MAX_FIELD_CHARS);
    if channel.name.is_empty() {
        return;
    }
    channel.id = channel_id(&channel.url, &channel.name);
    // 去重用哈希表：一个源几万频道时，逐条线性比对是 O(n²)，
    // 大源解析会卡出秒级停顿。
    if !seen.insert(channel.id.clone()) {
        return;
    }
    channels.push(channel);
}

pub fn channel_id(url: &str, name: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(url.as_bytes());
    hasher.update(b"\0");
    hasher.update(name.as_bytes());
    let digest = hasher.finalize();
    digest[..8].iter().map(|byte| format!("{byte:02x}")).collect()
}

// —— TXT（`分组,#genre#` + `频道名,URL`）——

fn parse_txt(text: &str, base: Option<&Url>) -> Result<ParsedPlaylist, String> {
    let mut playlist = ParsedPlaylist::default();
    let mut seen = HashSet::new();
    let mut group = String::new();
    for raw in text.split('\n') {
        let line = raw.trim_end_matches('\r').trim();
        if line.is_empty() || line.len() > MAX_LINE_BYTES || line.starts_with('#') {
            continue;
        }
        if let Some(name) = line.strip_suffix(",#genre#") {
            group = truncate_chars(name.trim(), 128);
            continue;
        }
        let Some((name, address)) = line.split_once(',') else {
            continue;
        };
        let name = truncate_chars(name.trim(), MAX_FIELD_CHARS);
        if name.is_empty() {
            continue;
        }
        let address = address.trim().trim_end_matches('$').trim();
        let Some(url) = resolve_media_url(address, base) else {
            continue;
        };
        let mut channel = Channel {
            id: channel_id(&url, &name),
            name,
            url,
            groups: vec![if group.is_empty() { UNGROUPED.to_owned() } else { group.clone() }],
            ..Channel::default()
        };
        if !seen.insert(channel.id.clone()) {
            continue;
        }
        channel.name.shrink_to_fit();
        playlist.channels.push(channel);
        if playlist.channels.len() > MAX_CHANNELS {
            return Err("频道数量超过 50000".into());
        }
    }
    if playlist.channels.is_empty() {
        return Err("没有解析到频道，请检查订阅地址".into());
    }
    Ok(playlist)
}

// —— 地址 ——

fn resolve_media_url(value: &str, base: Option<&Url>) -> Option<String> {
    if value.is_empty()
        || value.len() > MAX_URL_BYTES
        || value.chars().any(char::is_control)
        || value.contains('|')
    {
        return None;
    }
    let url = match Url::parse(value) {
        Ok(url) => url,
        Err(url::ParseError::RelativeUrlWithoutBase) => base?.join(value).ok()?,
        Err(_) => return None,
    };
    // 直播地址：HTTP(S) 优先；组播 / RTMP / RTSP 也交给播放器，不在这里拦。
    if !matches!(url.scheme(), "http" | "https" | "rtmp" | "rtmps" | "rtsp" | "udp" | "rtp") {
        return None;
    }
    if url.as_str().len() > MAX_URL_BYTES {
        return None;
    }
    let mut url = url;
    url.set_fragment(None);
    Some(url.to_string())
}

fn valid_http_url(value: &str) -> Option<String> {
    if value.is_empty()
        || value.len() > MAX_URL_BYTES
        || value.chars().any(char::is_control)
        || value.contains('|')
    {
        return None;
    }
    let url = Url::parse(value).ok()?;
    if !matches!(url.scheme(), "http" | "https") || url.host().is_none() {
        return None;
    }
    Some(url.to_string())
}

fn clean(value: &str) -> Option<String> {
    let value = value.trim();
    if value.is_empty() || value.chars().any(char::is_control) {
        return None;
    }
    Some(truncate_chars(value, MAX_FIELD_CHARS))
}

fn is_flag(value: &str) -> bool {
    matches!(value.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes")
}

fn truncate_chars(value: &str, limit: usize) -> String {
    if value.chars().count() <= limit {
        return value.to_owned();
    }
    value.chars().take(limit).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base() -> Url {
        Url::parse("https://example.invalid/list.m3u").unwrap()
    }

    #[test]
    fn m3u_parses_attributes_groups_and_epg() {
        let body = r#"#EXTM3U url-tvg="https://example.invalid/epg.xml"
#EXTINF:-1 tvg-id="cctv1" tvg-name="CCTV-1" tvg-logo="https://example.invalid/1.png" group-title="央视;综合" tvg-chno="1",CCTV-1 综合
https://example.invalid/live/1.m3u8
#EXTGRP:地方
#EXTINF:-1,湖南卫视
#EXTVLCOPT:http-user-agent=special-agent
#EXTVLCOPT:http-referrer=https://example.invalid/
http://example.invalid/live/2.m3u8
"#;
        let parsed = parse(body.as_bytes(), Some(&base())).unwrap();
        assert_eq!(parsed.tvg_urls, vec!["https://example.invalid/epg.xml"]);
        assert_eq!(parsed.channels.len(), 2);
        let first = &parsed.channels[0];
        assert_eq!(first.name, "CCTV-1 综合");
        assert_eq!(first.tvg_id.as_deref(), Some("cctv1"));
        assert_eq!(first.groups, vec!["央视", "综合"]);
        assert_eq!(first.number.as_deref(), Some("1"));
        let second = &parsed.channels[1];
        assert_eq!(second.groups, vec!["地方"]);
        assert_eq!(second.headers[0].name, "User-Agent");
        assert_eq!(second.headers[0].value, "special-agent");
        assert_eq!(second.headers[1].name, "Referer");
        assert!(second.id.len() >= 16);
    }

    #[test]
    fn m3u_skips_bad_rows_instead_of_failing() {
        let body = r#"#EXTM3U
#EXTINF:-1,Good
rtmp://example.invalid/live/1
#EXTINF:-1,Bad
file:///etc/passwd
#EXTINF:-1,相对地址
relative/live.m3u8
"#;
        let parsed = parse(body.as_bytes(), Some(&base())).unwrap();
        assert_eq!(parsed.channels.len(), 2);
        assert_eq!(parsed.channels[0].url, "rtmp://example.invalid/live/1");
        assert_eq!(parsed.channels[1].url, "https://example.invalid/relative/live.m3u8");
    }

    #[test]
    fn txt_uses_genre_groups() {
        let body = "\u{feff}央视频道,#genre#\r\nCCTV-1,http://example.invalid/1\r\nCCTV-2,http://example.invalid/2\r\n地方频道,#genre#\r\n湖南卫视,http://example.invalid/3$\r\n# 注释\n";
        let parsed = parse(body.as_bytes(), None).unwrap();
        assert_eq!(parsed.channels.len(), 3);
        assert_eq!(parsed.channels[0].group_label(), "央视频道");
        assert_eq!(parsed.channels[2].group_label(), "地方频道");
        assert_eq!(parsed.channels[2].url, "http://example.invalid/3");
    }

    #[test]
    fn txt_without_genre_is_ungrouped() {
        let body = "CCTV-1,http://example.invalid/1\n";
        let parsed = parse(body.as_bytes(), None).unwrap();
        assert_eq!(parsed.channels[0].group_label(), UNGROUPED);
    }

    #[test]
    fn duplicate_rows_keep_one_channel() {
        let body = "#EXTM3U\n#EXTINF:-1,A\nhttp://example.invalid/a\n#EXTINF:-1,A\nhttp://example.invalid/a\n";
        let parsed = parse(body.as_bytes(), None).unwrap();
        assert_eq!(parsed.channels.len(), 1);
    }
}
