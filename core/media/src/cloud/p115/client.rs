//! 115 目录、文件信息与播放直链。
//!
//! 接口事实来自调研文档 §3.3 / §3.4：
//! - 列表：`GET https://webapi.115.com/files`，`aid=1`、`cid`、`o`、`asc`、
//!   `offset`、`limit`（单页上限 1150）、`show_dir=1`；
//! - 文件信息：`GET https://webapi.115.com/files/get_info?file_id=|pick_code=`；
//! - 直链：`POST https://proapi.115.com/app/chrome/downurl?t=<unix>`，表单
//!   `data=<m115 封包>`。响应有两种形态：
//!   1. 200：`data` 封包解开即直链（空 UA 走这条，链是 `f=1`）；
//!   2. 302：`Location` 指向 `dl.115cdn.net/files/dl302?t=...` 中转，必须用
//!      不跟随重定向的客户端手动 GET 那一跳，读中转下发的封包才是真直链；
//!      中转的 `Set-Cookie` 才是 `f=3` 播放要带的 Cookie（302 上的作后备）。
//!
//! 取链两跳默认用空 UA（`P115Options::play_user_agent`），115 因此发 `f=1`：
//! 播放时保持无 UA 即可，不需要 Cookie。登录/列目录仍用浏览器 UA。
//!
//! 播放请求头里**不放登录 Cookie**：带登录 Cookie 去 CDN 会 403；只放中转
//! 下发的 Cookie（如有）。

use std::collections::BTreeMap;
use std::fmt;

use reqwest::blocking::Response;
use reqwest::header::SET_COOKIE;
use serde::Serialize;
use serde_json::{json, Value};
use url::Url;

use crate::models::HttpHeader;

use super::super::{
    json_i64, json_scalar, json_u64, now_secs, CloudError, CloudErrorKind, CloudResult,
};
use super::{m115, provider_changed, P115, MAX_PAGE_LIMIT, REFERER_115};

/// 列表排序字段。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum P115Sort {
    /// 按修改时间（115 的 `user_ptime`），默认倒序，最近改动的在前。
    #[default]
    UpdateTime,
    Name,
    Size,
    Type,
}

impl P115Sort {
    pub(crate) fn as_query(self) -> &'static str {
        match self {
            Self::UpdateTime => "user_ptime",
            Self::Name => "file_name",
            Self::Size => "file_size",
            Self::Type => "file_type",
        }
    }

    pub fn from_str(value: &str) -> CloudResult<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "" | "update_time" | "updated" | "time" | "user_ptime" => Ok(Self::UpdateTime),
            "name" | "file_name" => Ok(Self::Name),
            "size" | "file_size" => Ok(Self::Size),
            "type" | "file_type" => Ok(Self::Type),
            other => Err(CloudError::invalid_input(&format!("排序 {other}"))),
        }
    }
}

/// 目录列举的条目过滤。115 没有可靠的「只看目录」参数，统一在客户端过滤。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum EntryFilter {
    #[default]
    All,
    Directories,
    Files,
}

impl EntryFilter {
    pub fn from_str(value: &str) -> CloudResult<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "" | "all" => Ok(Self::All),
            "dir" | "dirs" | "directories" | "folder" | "folders" => Ok(Self::Directories),
            "file" | "files" => Ok(Self::Files),
            other => Err(CloudError::invalid_input(&format!("过滤 {other}"))),
        }
    }
}

/// 115 目录里的一个条目。字段是核心内部约定，camelCase 输出给三端。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudEntry {
    /// 文件是 `fid`，目录是 `cid`。
    pub id: String,
    pub parent_id: String,
    pub name: String,
    pub is_dir: bool,
    pub size: u64,
    pub sha1: String,
    pub pickcode: String,
    pub updated_at: String,
    pub thumb_url: String,
}

/// 一页目录。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DirPage {
    /// 服务端返回的总条目数（不受 `filter` 影响）。
    pub total: u64,
    pub offset: u64,
    pub limit: u32,
    pub entries: Vec<CloudEntry>,
    pub next_offset: u64,
    pub has_more: bool,
}

/// 播放直链 + 必须随请求发送的头部。
///
/// 自定义 `Debug`：`headers` 里有播放 Cookie，`url` 的 query 是播放签名，
/// 两者都不能进日志（与 quark 的 `PlayLink` 同口径）。
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PlayLink {
    pub url: String,
    pub headers: Vec<HttpHeader>,
    /// 115 不返回直链有效期；`None` 表示未知。Phase 0 实测后填。
    pub expires_in_seconds: Option<u64>,
    /// 115 返回的文件大小（字节），用于界面提示，不参与鉴权。
    pub file_size: Option<u64>,
}

impl fmt::Debug for PlayLink {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let host = Url::parse(&self.url)
            .ok()
            .and_then(|url| url.host_str().map(str::to_owned));
        let header_names: Vec<&str> = self
            .headers
            .iter()
            .map(|header| header.name.as_str())
            .collect();
        f.debug_struct("PlayLink")
            .field("host", &host)
            .field("headers", &header_names)
            .field("expires_in_seconds", &self.expires_in_seconds)
            .field("file_size", &self.file_size)
            .finish_non_exhaustive()
    }
}

impl P115 {
    /// 列一页目录。`cid` 根目录为 `"0"`；`limit` 会被夹到 1..=1150。
    pub fn list_dir(
        &self,
        cid: &str,
        offset: u64,
        limit: u32,
        order: P115Sort,
        asc: bool,
        filter: EntryFilter,
    ) -> CloudResult<DirPage> {
        let cid = normalize_id(cid, "0")?;
        let limit = limit.clamp(1, MAX_PAGE_LIMIT);
        let url = format!("{}/files", self.http.options.endpoints.webapi);
        let query = vec![
            ("aid", "1".to_owned()),
            ("cid", cid),
            ("o", order.as_query().to_owned()),
            ("asc", if asc { "1" } else { "0" }.to_owned()),
            ("offset", offset.to_string()),
            ("limit", limit.to_string()),
            ("show_dir", "1".to_owned()),
            ("snap", "0".to_owned()),
            ("natsort", "0".to_owned()),
            ("record_open_time", "1".to_owned()),
            ("format", "json".to_owned()),
            ("fc_mix", "0".to_owned()),
        ];
        let value = self.get_json(&url, &query, true, true)?;
        parse_dir_page(&value, offset, limit, filter)
    }

    /// 按 500 条一页拉完整个目录。
    ///
    /// 设置硬上限，防止接口异常时无限翻页；首版只给「外挂字幕所在目录」这类
    /// 小目录用，不用于全盘扫描。
    pub fn list_all(&self, cid: &str, filter: EntryFilter) -> CloudResult<Vec<CloudEntry>> {
        const PAGE: u32 = 500;
        const MAX_ENTRIES: usize = 10_000;
        let mut entries = Vec::new();
        let mut offset = 0u64;
        loop {
            let page = self.list_dir(cid, offset, PAGE, P115Sort::UpdateTime, false, filter)?;
            entries.extend(page.entries);
            if entries.len() > MAX_ENTRIES {
                return Err(CloudError::new(
                    CloudErrorKind::TooLarge,
                    format!("115 目录条目超过 {MAX_ENTRIES} 条上限"),
                ));
            }
            if !page.has_more || page.next_offset <= offset {
                break;
            }
            offset = page.next_offset;
        }
        Ok(entries)
    }

    /// 文件信息。`fileId` 与 `pickCode` 二选一，`fileId` 优先。
    pub fn file_info(
        &self,
        file_id: Option<&str>,
        pick_code: Option<&str>,
    ) -> CloudResult<CloudEntry> {
        let (key, value) = match (
            file_id.map(str::trim).filter(|value| !value.is_empty()),
            pick_code.map(str::trim).filter(|value| !value.is_empty()),
        ) {
            (Some(id), _) => ("file_id", normalize_id(id, "0")?),
            (None, Some(code)) => ("pick_code", validate_pickcode(code)?.to_owned()),
            _ => return Err(CloudError::invalid_input("fileId 或 pickCode")),
        };
        let url = format!("{}/files/get_info", self.http.options.endpoints.webapi);
        let query = [(key, value)];
        let value = self.get_json(&url, &query, true, true)?;
        let item = match value.get("data") {
            Some(Value::Array(items)) => items.first(),
            Some(Value::Object(_)) => value.get("data"),
            _ => None,
        };
        let entry = item
            .and_then(parse_entry)
            .ok_or_else(|| CloudError::new(CloudErrorKind::NotFound, "115 文件不存在或已删除"))?;
        Ok(entry)
    }

    /// 取播放直链。
    ///
    /// 返回的 `headers` 必须原样交给播放器；`User-Agent` 要与取链时完全一致
    /// （默认空值），否则 CDN 会拒绝。
    pub fn play_url(&self, pickcode: &str) -> CloudResult<PlayLink> {
        let pickcode = validate_pickcode(pickcode)?;
        let payload = serde_json::to_vec(&json!({ "pickcode": pickcode }))
            .map_err(|_| CloudError::new(CloudErrorKind::Internal, "无法构造 115 取链请求"))?;
        let sealed = m115::seal(&payload);
        let url = format!("{}/app/chrome/downurl", self.http.options.endpoints.proapi);
        let user_agent = self.http.options.play_user_agent.clone();
        let response = self.execute_with_agent(true, &user_agent, || {
            self.http
                .raw
                .post(&url)
                .query(&[("t", now_secs().to_string())])
                .form(&[("data", sealed.clone())])
        })?;

        if response.status().is_redirection() {
            return self.play_link_from_redirect(response, &user_agent);
        }
        let value = self.read_json(response)?;
        let (url, file_size) = decode_download_payload(&value)?;
        // 200 分支是 f=1 链接：UA + Referer 足够，不带任何 Cookie。
        Ok(PlayLink {
            url,
            headers: play_headers(&user_agent, None),
            expires_in_seconds: None,
            file_size,
        })
    }

    /// 302 → `dl.115cdn.net/files/dl302` 中转。真正的直链与播放 Cookie 都在
    /// 第二跳；`Location` 只是中转地址，不能当播放地址返回。
    fn play_link_from_redirect(
        &self,
        response: Response,
        user_agent: &str,
    ) -> CloudResult<PlayLink> {
        let location = response
            .headers()
            .get(reqwest::header::LOCATION)
            .and_then(|value| value.to_str().ok())
            .ok_or_else(|| provider_changed("115 302 响应缺少 Location"))?;
        let relay = absolute_url(&self.http.options.endpoints.proapi, location)?;
        let relay = super::trusted_115_url(relay.as_str())?;
        let relay_url = relay.to_string();
        // 中转要带 302 上的 Set-Cookie（acw_tc 一类），但绝不能带登录 Cookie。
        let relay_cookie = collect_set_cookies(&response);
        let response = self.execute_with_agent(false, user_agent, || {
            let mut request = self.http.raw.get(&relay_url);
            if !relay_cookie.is_empty() {
                request = request.header(reqwest::header::COOKIE, relay_cookie.as_str());
            }
            request
        })?;
        let status = response.status();
        if status.is_redirection() {
            return Err(
                provider_changed("115 中转地址再次重定向").with_status(status.as_u16())
            );
        }
        // 中转下发的 Cookie（通常是随机名 + 36 小时 path 限制）才是 f=3
        // 播放要用的；没有就退回 302 上的那枚。
        let cookie = {
            let relayed = collect_set_cookies(&response);
            if relayed.is_empty() { relay_cookie } else { relayed }
        };
        let value = self.read_json(response)?;
        let (url, file_size) = decode_download_payload(&value)?;
        Ok(PlayLink {
            url,
            headers: play_headers(user_agent, Some(&cookie)),
            expires_in_seconds: None,
            file_size,
        })
    }
}

fn parse_dir_page(
    value: &Value,
    offset: u64,
    limit: u32,
    filter: EntryFilter,
) -> CloudResult<DirPage> {
    let map = value
        .as_object()
        .ok_or_else(|| provider_changed("115 列表响应不是对象"))?;
    let items: &[Value] = match map.get("data").or_else(|| map.get("files")) {
        Some(Value::Array(items)) => items.as_slice(),
        Some(Value::Null) | None => &[],
        _ => return Err(provider_changed("115 列表响应 data 不是数组")),
    };
    let count = json_u64(map.get("count"));
    let total = count.unwrap_or(items.len() as u64);
    let response_offset = json_u64(map.get("offset")).unwrap_or(offset);
    let page_limit = json_u64(map.get("limit"))
        .and_then(|value| u32::try_from(value).ok())
        .unwrap_or(limit);
    let raw_count = items.len() as u64;

    let entries: Vec<CloudEntry> = items
        .iter()
        .filter_map(parse_entry)
        .filter(|entry| match filter {
            EntryFilter::All => true,
            EntryFilter::Directories => entry.is_dir,
            EntryFilter::Files => !entry.is_dir,
        })
        .collect();
    let next_offset = response_offset.saturating_add(raw_count);
    // 115 现状必返 `count`，缺失只是防御缺口：旧逻辑回退 `total = 本页条数`，
    // 满页也会判定 `has_more = false`，`list_all` 会在第一页 500 条处静默截断。
    // 这里不满页即终止、满页保守地当作「可能还有」，下一页返回短页自然收敛；
    // `count` 在时语义与原来完全一致（含 `filter` 只影响 `entries` 不影响翻页）。
    let has_more = match count {
        Some(_) => next_offset < total,
        None => raw_count >= u64::from(page_limit),
    };
    Ok(DirPage {
        total,
        offset: response_offset,
        limit: page_limit,
        entries,
        next_offset,
        has_more,
    })
}

fn parse_entry(item: &Value) -> Option<CloudEntry> {
    let object = item.as_object()?;
    let scalar = |keys: &[&str]| -> Option<String> {
        keys.iter()
            .find_map(|key| json_scalar(object.get(*key)))
            .filter(|value| !value.is_empty())
    };
    let fid = scalar(&["fid"]).unwrap_or_default();
    let cid = scalar(&["cid", "category_id"]).unwrap_or_default();
    let is_dir = fid.is_empty();
    let id = if is_dir { cid.clone() } else { fid };
    if id.is_empty() {
        return None;
    }
    let name = scalar(&["n", "fn", "file_name"])?;
    Some(CloudEntry {
        id,
        parent_id: if is_dir {
            scalar(&["pid", "parent_id"]).unwrap_or_default()
        } else {
            cid
        },
        name,
        is_dir,
        size: ["s", "fs", "file_size"]
            .iter()
            .find_map(|key| json_u64(object.get(*key)))
            .unwrap_or(0),
        sha1: scalar(&["sha", "sha1"]).unwrap_or_default(),
        pickcode: scalar(&["pc", "pick_code"]).unwrap_or_default(),
        updated_at: scalar(&["t", "te", "tp", "update_time"]).unwrap_or_default(),
        thumb_url: scalar(&["u", "thumb", "v_img"]).unwrap_or_default(),
    })
}

/// 115 取链响应的负载是 `{pickcode: {url: {url, client}, file_size, ...}}`
/// 或 `{url: {...}}`；两种形态都兼容。
fn extract_download(parsed: &Value) -> CloudResult<(String, Option<u64>)> {
    let object = parsed
        .as_object()
        .ok_or_else(|| provider_changed("115 取链负载不是对象"))?;
    let candidate = if object.contains_key("url") {
        parsed
    } else {
        object
            .values()
            .find(|value| value.get("url").is_some())
            .ok_or_else(|| provider_changed("115 取链负载缺少 url"))?
    };
    let url = match candidate.get("url") {
        Some(Value::String(text)) => text.clone(),
        Some(Value::Object(map)) => map
            .get("url")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned(),
        _ => String::new(),
    };
    if url.is_empty() {
        return Err(CloudError::new(
            CloudErrorKind::NotFound,
            "115 没有返回可用的播放直链",
        ));
    }
    let parsed_url = super::trusted_115_url(&url)?;
    let file_size = candidate
        .get("file_size")
        .and_then(|value| json_i64(Some(value)));
    if matches!(file_size, Some(size) if size < 0) {
        return Err(CloudError::new(
            CloudErrorKind::NotFound,
            "115 文件为空或已被删除",
        ));
    }
    Ok((
        parsed_url.to_string(),
        file_size.and_then(|size| u64::try_from(size).ok()),
    ))
}

/// 解析取链响应：`data` 通常是 m115 封包字符串，解开后是
/// `{pickcode: {url: {url}, file_size}}`。上游若直接给明文 JSON 也兼容。
fn decode_download_payload(value: &Value) -> CloudResult<(String, Option<u64>)> {
    super::check_api_state(value)?;
    match value.get("data") {
        Some(Value::String(text)) => {
            let decoded = m115::unseal(text)
                .ok()
                .and_then(|plain| serde_json::from_slice::<Value>(&plain).ok())
                .or_else(|| serde_json::from_str::<Value>(text).ok())
                .ok_or_else(|| provider_changed("115 取链响应 data 无法解析"))?;
            extract_download(&decoded)
        }
        Some(data @ (Value::Object(_) | Value::Array(_))) => extract_download(data),
        Some(_) => Err(provider_changed("115 取链响应 data 不是字符串")),
        None => Err(provider_changed("115 取链响应缺少 data")),
    }
}

/// 播放头：UA 与取链时完全一致（默认是空值，明确要求播放端不要用默认
/// 浏览器 UA，否则 `f=1` 链接会 403）；Referer 固定 115；Cookie 只放中转
/// 下发的 Set-Cookie，从不放登录 Cookie。
fn play_headers(user_agent: &str, cookie: Option<&str>) -> Vec<HttpHeader> {
    let mut headers = vec![
        HttpHeader {
            name: "User-Agent".into(),
            value: user_agent.to_owned(),
        },
        HttpHeader {
            name: "Referer".into(),
            value: REFERER_115.into(),
        },
    ];
    if let Some(cookie) = cookie.filter(|value| !value.is_empty()) {
        headers.push(HttpHeader {
            name: "Cookie".into(),
            value: cookie.to_owned(),
        });
    }
    headers
}

fn collect_set_cookies(response: &Response) -> String {
    let mut cookies: BTreeMap<String, String> = BTreeMap::new();
    for value in response.headers().get_all(SET_COOKIE).iter() {
        let Ok(text) = value.to_str() else {
            continue;
        };
        let Some(pair) = text.split(';').next() else {
            continue;
        };
        if let Some((name, value)) = pair.split_once('=') {
            if !name.trim().is_empty() {
                cookies.insert(name.trim().to_owned(), value.trim().to_owned());
            }
        }
    }
    cookies
        .into_iter()
        .map(|(name, value)| format!("{name}={value}"))
        .collect::<Vec<_>>()
        .join("; ")
}

fn absolute_url(base: &str, location: &str) -> CloudResult<Url> {
    Url::parse(location)
        .or_else(|_| {
            Url::parse(base)
                .and_then(|base| base.join(location))
        })
        .map_err(|_| provider_changed("115 返回的播放地址不是合法 URL"))
}

fn normalize_id(raw: &str, default: &str) -> CloudResult<String> {
    let value = raw.trim();
    let value = if value.is_empty() { default } else { value };
    if value.len() > 32 || !value.chars().all(|ch| ch.is_ascii_digit()) {
        return Err(CloudError::invalid_input("cid/fileId"));
    }
    Ok(value.to_owned())
}

fn validate_pickcode(raw: &str) -> CloudResult<&str> {
    let value = raw.trim();
    if value.is_empty() || value.len() > 128 || value.chars().any(char::is_control) {
        return Err(CloudError::invalid_input("pickcode"));
    }
    Ok(value)
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;
    use std::time::Duration;

    use super::*;
    use crate::cloud::p115::tests::test_options;
    use crate::cloud::p115::Credential;
    use crate::cloud::test_http::{MockServer, Reply};
    use crate::cloud::RateLimiter;

    fn credential() -> Credential {
        Credential::parse("UID=1; CID=2; SEID=3; KID=4").unwrap()
    }

    fn client(server: &MockServer) -> P115 {
        P115::with_credential(credential(), test_options(server.base())).unwrap()
    }

    fn client_with(server: &MockServer, mut options: super::super::P115Options) -> P115 {
        options.endpoints.qrcode = server.base().into();
        options.endpoints.passport = server.base().into();
        options.endpoints.webapi = server.base().into();
        options.endpoints.my = server.base().into();
        options.endpoints.proapi = server.base().into();
        P115::with_credential(credential(), options).unwrap()
    }

    #[test]
    fn list_dir_sends_documented_query_and_parses_entries() {
        let body = r#"{"state":true,"count":3,"offset":0,"limit":500,"data":[
            {"cid":"11","pid":"0","n":"Movies","t":"2026-12-10 10:00"},
            {"fid":"21","cid":"11","n":"Movie.mkv","s":"123456789012","sha":"ABC","pc":"pc21","u":"https://thumb.115.com/t.jpg","t":"2026-12-10 09:00"},
            {"fid":"22","cid":"11","n":"Show","s":0,"sha":"","pc":""}
        ]}"#;
        let server = MockServer::start(vec![Reply::json(200, body)]);
        let page = client(&server)
            .list_dir("11", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap();
        assert_eq!(page.total, 3);
        assert_eq!(page.entries.len(), 3);
        assert!(page.entries[0].is_dir);
        assert_eq!(page.entries[0].id, "11");
        assert_eq!(page.entries[1].id, "21");
        assert_eq!(page.entries[1].parent_id, "11");
        assert_eq!(page.entries[1].size, 123456789012);
        assert_eq!(page.entries[1].pickcode, "pc21");
        assert_eq!(page.entries[1].thumb_url, "https://thumb.115.com/t.jpg");
        assert_eq!(page.entries[2].id, "22");
        assert!(!page.entries[2].is_dir);
        assert!(!page.has_more);
        assert_eq!(page.next_offset, 3);

        let request = &server.requests()[0];
        assert_eq!(request.path.split('?').next().unwrap(), "/files");
        for token in [
            "aid=1",
            "cid=11",
            "o=user_ptime",
            "asc=0",
            "offset=0",
            "limit=500",
            "show_dir=1",
            "format=json",
        ] {
            assert!(request.path.contains(token), "{token} missing in {}", request.path);
        }
        assert_eq!(request.headers["cookie"], "UID=1; CID=2; SEID=3; KID=4");
    }

    #[test]
    fn missing_count_uses_full_page_heuristic() {
        // 防御缺口：115 现状必返 `count`；缺失时满页保守当作「可能还有更多」
        // （`list_all` 不再在第一页 500 条处静默截断），短页即终止。
        // `count` 在时语义不变（既有测试覆盖）。
        let items = |count: usize| -> String {
            (0..count)
                .map(|index| format!(r#"{{"fid":"{index}","cid":"11","n":"f{index}"}}"#))
                .collect::<Vec<_>>()
                .join(",")
        };
        let full = format!(r#"{{"state":true,"offset":0,"limit":3,"data":[{}]}}"#, items(3));
        let server = MockServer::start(vec![Reply::json(200, &full)]);
        let page = client(&server)
            .list_dir("11", 0, 3, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap();
        assert!(page.has_more, "count 缺失的满页应视为可能还有更多");
        assert_eq!(page.total, 3);
        assert_eq!(page.next_offset, 3);

        let short = format!(r#"{{"state":true,"offset":0,"limit":3,"data":[{}]}}"#, items(2));
        let server = MockServer::start(vec![Reply::json(200, &short)]);
        let page = client(&server)
            .list_dir("11", 0, 3, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap();
        assert!(!page.has_more);
        assert_eq!(page.total, 2);

        // list_all 端到端：count 缺失时翻到短页为止，不再静默截断。
        // 旧逻辑这里只会返回第一页的 3 条。
        let server = MockServer::start(vec![
            Reply::json(
                200,
                &format!(r#"{{"state":true,"offset":0,"limit":3,"data":[{}]}}"#, items(3)),
            ),
            Reply::json(
                200,
                &format!(r#"{{"state":true,"offset":3,"limit":3,"data":[{}]}}"#, items(1)),
            ),
        ]);
        let entries = client(&server).list_all("11", EntryFilter::All).unwrap();
        assert_eq!(entries.len(), 4);
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn sort_and_filter_names_map_to_query_values() {
        for (sort, expected) in [
            (P115Sort::UpdateTime, "user_ptime"),
            (P115Sort::Name, "file_name"),
            (P115Sort::Size, "file_size"),
            (P115Sort::Type, "file_type"),
        ] {
            assert_eq!(sort.as_query(), expected);
            assert_eq!(P115Sort::from_str(expected).unwrap(), sort);
        }
        assert_eq!(P115Sort::from_str("").unwrap(), P115Sort::UpdateTime);
        assert!(P115Sort::from_str("mtime").is_err());
        assert_eq!(
            EntryFilter::from_str("dirs").unwrap(),
            EntryFilter::Directories
        );
        assert_eq!(EntryFilter::from_str("file").unwrap(), EntryFilter::Files);
        assert!(EntryFilter::from_str("music").is_err());

        let body = r#"{"state":true,"count":2,"data":[
            {"cid":"11","n":"Dir"},
            {"fid":"21","cid":"11","n":"a.mkv"}
        ]}"#;
        let server = MockServer::start(vec![Reply::json(200, body)]);
        let page = client(&server)
            .list_dir("0", 0, 500, P115Sort::Name, true, EntryFilter::Files)
            .unwrap();
        assert_eq!(page.entries.len(), 1);
        assert!(!page.entries[0].is_dir);
        let path = &server.requests()[0].path;
        assert!(path.contains("o=file_name"));
        assert!(path.contains("asc=1"));
    }

    #[test]
    fn list_dir_filters_and_empty_pages() {
        let body = r#"{"state":true,"count":2,"data":[
            {"cid":"11","n":"Dir"},
            {"fid":"21","cid":"11","n":"a.mkv"}
        ]}"#;
        let server = MockServer::start(vec![Reply::json(200, body)]);
        let page = client(&server)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::Directories)
            .unwrap();
        assert_eq!(page.entries.len(), 1);
        assert!(page.entries[0].is_dir);
        assert_eq!(page.total, 2);

        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":true,"count":0,"data":[]}"#,
        )]);
        let page = client(&server)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap();
        assert!(page.entries.is_empty());
        assert_eq!(page.total, 0);
        assert!(!page.has_more);
    }

    #[test]
    fn list_all_walks_pages_until_total() {
        let server = MockServer::start(vec![
            page_body(0, 500, 1200, 500),
            page_body(500, 500, 1200, 500),
            page_body(1000, 500, 1200, 200),
        ]);
        let entries = client(&server).list_all("0", EntryFilter::All).unwrap();
        assert_eq!(entries.len(), 1200);
        let requests = server.requests();
        assert_eq!(requests.len(), 3);
        assert!(requests[0].path.contains("offset=0"));
        assert!(requests[1].path.contains("offset=500"));
        assert!(requests[2].path.contains("offset=1000"));
        assert!(requests[2].path.contains("limit=500"));
    }

    fn page_body(offset: u64, limit: u64, count: u64, items: usize) -> Reply {
        let data: Vec<String> = (0..items)
            .map(|index| {
                format!(
                    r#"{{"fid":"{}","cid":"0","n":"f{}.mkv","s":1}}"#,
                    offset as usize + index,
                    offset as usize + index
                )
            })
            .collect();
        Reply::json(
            200,
            &format!(
                r#"{{"state":true,"count":{count},"offset":{offset},"limit":{limit},"data":[{}]}}"#,
                data.join(",")
            ),
        )
    }

    #[test]
    fn file_info_requires_id_or_pickcode() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":true,"data":[{"fid":"21","cid":"11","n":"a.mkv","s":9,"pc":"p"}]}"#,
        )]);
        let entry = client(&server).file_info(Some("21"), None).unwrap();
        assert_eq!(entry.id, "21");
        assert_eq!(entry.size, 9);
        assert!(server.requests()[0].path.contains("file_id=21"));
        assert_eq!(
            client(&server)
                .file_info(None, None)
                .unwrap_err()
                .kind(),
            CloudErrorKind::InvalidInput
        );

        let server = MockServer::start(vec![Reply::json(200, r#"{"state":true,"data":[]}"#)]);
        assert_eq!(
            client(&server).file_info(Some("1"), None).unwrap_err().code(),
            "NOT_FOUND"
        );
    }

    fn sealed_body(pickcode: &str, url: &str) -> String {
        // 真实响应是服务端私钥签出的 m115 封包；单测无法伪造签名，这里用
        // 明文 JSON 字符串走 decode_download_payload 的兼容分支。
        // unseal 本身由 m115 的已知答案测试和 Phase 0 真实探测覆盖。
        let payload = json!({
            pickcode: {
                "file_name": "f.mkv",
                "file_size": 9,
                "url": { "url": url, "client": "" }
            }
        });
        json!({
            "state": true,
            "msg_code": 0,
            "msg": "",
            "data": payload.to_string(),
        })
        .to_string()
    }

    fn header<'a>(link: &'a PlayLink, name: &str) -> Option<&'a str> {
        link.headers
            .iter()
            .find(|header| header.name == name)
            .map(|header| header.value.as_str())
    }

    #[test]
    fn play_url_seals_request_and_follows_relay() {
        let direct = "https://cdnfhnfile.115cdn.net/f.mp4?t=1&f=3";
        let server = MockServer::start(vec![
            Reply::redirect(
                302,
                "/files/dl302?t=1&f=3",
                &[("Set-Cookie", "acw_tc=hop1; Path=/")],
            ),
            Reply::json(200, &sealed_body("abc", direct))
                .with_headers(&[("Set-Cookie", "relay=abc; Path=/f; HttpOnly")]),
        ]);
        let link = client(&server).play_url("abc").unwrap();
        assert_eq!(link.url, direct);
        assert_eq!(link.file_size, Some(9));
        assert_eq!(header(&link, "User-Agent"), Some(""));
        assert_eq!(header(&link, "Referer"), Some("https://115.com/"));
        let cookie = header(&link, "Cookie").unwrap();
        assert_eq!(cookie, "relay=abc");
        assert!(!cookie.contains("SEID"));
        assert!(!cookie.contains("acw_tc"));

        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        let request = &requests[0];
        assert_eq!(request.method, "POST");
        assert_eq!(request.path.split('?').next().unwrap(), "/app/chrome/downurl");
        assert!(request.path.contains("t="));
        assert!(request.headers["cookie"].contains("SEID=3"));
        assert!(!request.headers.contains_key("user-agent"));
        assert_eq!(
            form_value(&request.body, "data").as_deref(),
            Some("Yh9WU41Eh1K3HugApZGRhPhHYaf1qR/J8G/Lmlz7KXV9OhleWQZMdaIX4MxGZUjJBbHjOxSEzRk3EV8sMREIcin//zKOpbYmn78rkZkT1wwMHR8BQ4v5E5jL7eLMhcO+DpgjQ86V54m0dEi5zZaKV9i2JMsHbvBshK6RhjwQKCQ=")
        );

        // 中转二跳：带 302 的 acw_tc，但绝不带登录 Cookie。
        let relay = &requests[1];
        assert_eq!(relay.method, "GET");
        assert_eq!(relay.path, "/files/dl302?t=1&f=3");
        assert_eq!(relay.headers["cookie"], "acw_tc=hop1");
        assert!(!relay.headers["cookie"].contains("SEID"));
        assert!(!relay.headers.contains_key("user-agent"));
    }

    #[test]
    fn play_url_handles_302_and_merges_dl302_cookies() {
        // 中转没下发 Set-Cookie 时退回 302 上的两枚；直链取中转响应里的。
        let direct = "https://cdnfhnfile.115cdn.net/f.mp4?t=2&f=3";
        let server = MockServer::start(vec![
            Reply::redirect(
                302,
                "/files/dl302?t=2&f=3",
                &[
                    ("Set-Cookie", "dl302_token=abc; Path=/file; HttpOnly"),
                    ("Set-Cookie", "download_token=def; Path=/"),
                ],
            ),
            Reply::json(200, &sealed_body("pick21", direct)),
        ]);
        let link = client(&server).play_url("pick21").unwrap();
        assert_eq!(link.url, direct);
        assert_eq!(link.file_size, Some(9));
        let cookie = header(&link, "Cookie").unwrap();
        assert!(cookie.contains("dl302_token=abc"));
        assert!(cookie.contains("download_token=def"));
        assert!(!cookie.contains("SEID"));
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn play_link_debug_redacts_cookie_and_signature() {
        // `{:?}` 不得泄露播放 Cookie 与直链 query 里的签名（对齐 quark 的
        // 手写 Debug 口径）：只允许 host 与头名进日志。派生 Debug 会把
        // headers 里的 Cookie 原样打印，此测试在修复前应失败。
        let link = PlayLink {
            url: "https://cdnfhnfile.115.com/f.mp4?t=2&sign=SUPERSECRET".into(),
            headers: play_headers("UA-TEST", Some("acw_tc=SUPERSECRET; CID=cookievalue")),
            expires_in_seconds: None,
            file_size: Some(42),
        };
        let printed = format!("{link:?}");
        println!("PlayLink Debug 输出：{printed}");
        assert!(!printed.contains("SUPERSECRET"));
        assert!(!printed.contains("cookievalue"));
        assert!(!printed.contains("acw_tc"));
        assert!(!printed.contains("f.mp4"));
        // host 与头名允许出现，方便排查。
        assert!(printed.contains("cdnfhnfile.115.com"));
        assert!(printed.contains("Cookie"));
        assert!(printed.contains("User-Agent"));
    }

    #[test]
    fn play_url_rejects_foreign_redirect_host() {
        let server = MockServer::start(vec![Reply::redirect(
            302,
            "https://evil.test/file.mp4",
            &[],
        )]);
        assert_eq!(
            client(&server).play_url("pick21").unwrap_err().code(),
            "PROVIDER_CHANGED"
        );
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn play_url_rejects_foreign_direct_host() {
        let server = MockServer::start(vec![
            Reply::redirect(302, "/files/dl302?t=3&f=3", &[]),
            Reply::json(200, &sealed_body("pick21", "https://evil.test/f.mp4")),
        ]);
        assert_eq!(
            client(&server).play_url("pick21").unwrap_err().code(),
            "PROVIDER_CHANGED"
        );
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn play_url_rejects_relay_redirect_instead_of_following_it() {
        let server = MockServer::start(vec![
            Reply::redirect(302, "/files/dl302?t=4&f=3", &[]),
            Reply::redirect(302, "https://evil.test/next", &[]),
        ]);
        let error = client(&server).play_url("pick21").unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");
        assert_eq!(error.status(), Some(302));
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn play_url_returns_direct_link_from_200_payload() {
        let direct = "https://cdnfhnfile.115cdn.net/f.mp4?t=5&f=1";
        let server = MockServer::start(vec![Reply::json(200, &sealed_body("abc", direct))]);
        let link = client(&server).play_url("abc").unwrap();
        assert_eq!(link.url, direct);
        assert_eq!(link.file_size, Some(9));
        assert_eq!(header(&link, "User-Agent"), Some(""));
        assert_eq!(header(&link, "Referer"), Some("https://115.com/"));
        assert!(header(&link, "Cookie").is_none());
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn play_url_uses_configured_play_user_agent_on_both_hops() {
        let direct = "https://cdnfhnfile.115cdn.net/f.mp4?t=6&f=3";
        let server = MockServer::start(vec![
            Reply::redirect(302, "/files/dl302?t=6&f=3", &[]),
            Reply::json(200, &sealed_body("pick21", direct)),
        ]);
        let mut options = test_options(server.base());
        options.play_user_agent = "Mozilla/5.0 115Browser/27.0.5.7".into();
        let link = client_with(&server, options).play_url("pick21").unwrap();
        assert_eq!(
            header(&link, "User-Agent"),
            Some("Mozilla/5.0 115Browser/27.0.5.7")
        );
        let requests = server.requests();
        assert_eq!(
            requests[0].headers["user-agent"],
            "Mozilla/5.0 115Browser/27.0.5.7"
        );
        assert_eq!(
            requests[1].headers["user-agent"],
            "Mozilla/5.0 115Browser/27.0.5.7"
        );
    }

    #[test]
    fn play_url_maps_not_found_and_bad_payload() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":false,"code":50003,"error":"pickcode not exist"}"#,
        )]);
        assert_eq!(
            client(&server).play_url("missing").unwrap_err().code(),
            "NOT_FOUND"
        );

        let server = MockServer::start(vec![Reply::dynamic(|_| {
            Reply::json(200, r#"{"state":true,"data":"aGVsbG8="}"#)
        })]);
        assert!(client(&server).play_url("x").is_err());
    }

    #[test]
    fn auth_rate_risk_and_non_json_are_classified() {
        let cases = [
            (
                r#"{"state":false,"code":99,"error":"not login"}"#,
                "AUTH_EXPIRED",
            ),
            (
                r#"{"state":false,"errno":911,"error":"操作频繁"}"#,
                "RATE_LIMITED",
            ),
            (
                r#"{"state":false,"errtype":"风控拦截","error":"请完成人机验证"}"#,
                "RISK_CONTROL",
            ),
        ];
        for (body, code) in cases {
            let server = MockServer::start(vec![Reply::json(200, body)]);
            let error = client(&server).list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
                .unwrap_err();
            assert_eq!(error.code(), code, "{body}");
        }

        let server = MockServer::start(vec![Reply::text(200, "<html>denied</html>")]);
        let error = client(&server)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");
    }

    #[test]
    fn oversized_and_malformed_responses_are_bounded() {
        let server = MockServer::start(vec![Reply::json(
            200,
            &format!(r#"{{"state":true,"data":[],"padding":"{}"}}"#, "x".repeat(2048)),
        )]);
        let mut options = test_options(server.base());
        options.max_json_bytes = 512;
        let error = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RESPONSE_TOO_LARGE");

        let server = MockServer::start(vec![Reply::json(200, r#"{"state":true,"data":{}}"#)]);
        let error = client(&server)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");
    }

    #[test]
    fn retries_transient_server_errors_then_succeeds() {
        let server = MockServer::start(vec![
            Reply::text(503, "busy"),
            Reply::json(200, r#"{"state":true,"count":0,"data":[]}"#),
        ]);
        let mut options = test_options(server.base());
        options.retry.max_attempts = 3;
        options.retry.base_delay = Duration::from_millis(1);
        options.retry.max_delay = Duration::from_millis(2);
        let page = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap();
        assert!(page.entries.is_empty());
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn stops_after_max_retry_attempts() {
        let server = MockServer::start(vec![
            Reply::text(500, "down"),
            Reply::text(500, "down"),
            Reply::text(500, "down"),
        ]);
        let mut options = test_options(server.base());
        options.retry.max_attempts = 3;
        options.retry.base_delay = Duration::from_millis(1);
        options.retry.max_delay = Duration::from_millis(2);
        let error = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "NETWORK_UNAVAILABLE");
        assert_eq!(server.requests().len(), 3);
    }

    #[test]
    fn http_429_retries_then_succeeds() {
        // HTTP 429（不是 JSON body 里的 errno=911）：排空响应、退避后重试应成功。
        let server = MockServer::start(vec![
            Reply::text(429, "slow down"),
            Reply::json(200, r#"{"state":true,"count":0,"data":[]}"#),
        ]);
        let mut options = test_options(server.base());
        options.retry.max_attempts = 3;
        options.retry.base_delay = Duration::from_millis(1);
        options.retry.max_delay = Duration::from_millis(2);
        let page = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap();
        assert!(page.entries.is_empty());
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn http_429_exhausts_attempts_and_returns_rate_limited() {
        // 连续 429 直到 max_attempts：返回 RATE_LIMITED，重试次数正好用满。
        let server = MockServer::start(vec![
            Reply::text(429, "slow down"),
            Reply::text(429, "slow down"),
            Reply::text(429, "slow down"),
        ]);
        let mut options = test_options(server.base());
        options.retry.max_attempts = 3;
        options.retry.base_delay = Duration::from_millis(1);
        options.retry.max_delay = Duration::from_millis(2);
        let error = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RATE_LIMITED");
        assert_eq!(error.api_code(), Some(429));
        assert_eq!(server.requests().len(), 3);
    }

    #[test]
    fn http_429_penalizes_the_shared_limiter() {
        // 真实限速器：429 分支应触发 30s 冷却，之后的新请求必须被压住。
        // 若冷却失效（旧 bug：冷却写在 `last` 里被 acquire 覆盖），acquire 约
        // 0.5s 就返回，下面的断言会失败。
        let limiter = Arc::new(RateLimiter::new(2.0, 4.0));
        let server = MockServer::start(vec![Reply::text(429, "slow down")]);
        let mut options = test_options(server.base());
        options.limiter = Some(limiter.clone());
        options.retry.max_attempts = 1;
        let error = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RATE_LIMITED");

        let finished = Arc::new(AtomicBool::new(false));
        let flag = finished.clone();
        let shared = limiter.clone();
        std::thread::spawn(move || {
            shared.acquire();
            flag.store(true, Ordering::SeqCst);
        });
        std::thread::sleep(Duration::from_millis(1_500));
        assert!(
            !finished.load(Ordering::SeqCst),
            "429 后限速器应仍处于 penalize 冷却中"
        );
    }

    #[test]
    fn http_429_drain_stops_at_size_limit() {
        // 超大正文的 429：排空在 max_json_bytes 处停手，不影响重试衔接与最终错误。
        let body = "x".repeat(64 * 1024);
        let server = MockServer::start(vec![
            Reply::text(429, &body),
            Reply::text(429, &body),
        ]);
        let mut options = test_options(server.base());
        options.max_json_bytes = 1024;
        options.retry.max_attempts = 2;
        options.retry.base_delay = Duration::from_millis(1);
        options.retry.max_delay = Duration::from_millis(2);
        let error = client_with(&server, options)
            .list_dir("0", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RATE_LIMITED");
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn invalid_ids_are_rejected_without_network() {
        let server = MockServer::start(vec![]);
        let error = client(&server)
            .list_dir("abc", 0, 500, P115Sort::UpdateTime, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.kind(), CloudErrorKind::InvalidInput);
        assert!(server.requests().is_empty());
        assert!(client(&server).play_url("").is_err());
    }

    #[test]
    fn client_debug_does_not_leak_cookie() {
        let server = MockServer::start(vec![]);
        let client = P115::with_credential(
            Credential::parse("UID=1; CID=2; SEID=SUPER-SECRET").unwrap(),
            test_options(server.base()),
        )
        .unwrap();
        let text = format!("{client:?}");
        assert!(!text.contains("SUPER-SECRET"));
    }

    fn form_value(body: &str, key: &str) -> Option<String> {
        url::form_urlencoded::parse(body.as_bytes())
            .find(|(name, _)| name == key)
            .map(|(_, value)| value.into_owned())
    }
}
