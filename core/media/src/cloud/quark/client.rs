//! 夸克目录列举与播放直链。
//!
//! 接口事实来自调研文档 §4.3 / §4.4，并对照 MIT 的 rclone Quark 后端：
//! - 列表：`GET https://drive-pc.quark.cn/1/clouddrive/file/sort`
//!   （`pr=ucpro&fr=pc&pdir_fid&_page&_size&_fetch_total&_sort`），单页最多 100；
//! - 直链：`POST /1/clouddrive/file/download`，body `{"fids":[...]}`；
//!   响应可能是 `data[].download_url`，也可能是 `task_id`，需要轮询
//!   `GET /1/clouddrive/task?task_id=...&retry_index=0`（`status=2` 完成、`3` 失败）。
//!
//! 直链签名绑定**签发时**的 Cookie：播放头必须用取链那一刻的 Cookie 快照，
//! 不能用响应轮换后的新值（调研 §4.4 与 OpenList 驱动的实测说明）。

use std::fmt;

use reqwest::Method;
use serde::Serialize;
use serde_json::{json, Map, Value};

use crate::models::HttpHeader;

use crate::cloud::{
    json_bool, json_i64, json_scalar, json_str, json_u64, CloudError, CloudErrorKind, CloudResult,
};
use super::{provider_changed, trusted_quark_url, Quark, MAX_PAGE_SIZE, REFERER_QUARK};

/// 列表排序字段。夸克 PC 接口确认支持的字段见调研 §4.3。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum QuarkSort {
    /// 最近修改优先（默认）。
    #[default]
    UpdatedAt,
    Name,
    /// 目录优先，不额外排序。
    FileType,
}

impl QuarkSort {
    pub fn from_str(value: &str) -> CloudResult<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "" | "updated_at" | "updated" | "time" => Ok(Self::UpdatedAt),
            "name" | "file_name" => Ok(Self::Name),
            "type" | "file_type" => Ok(Self::FileType),
            other => Err(CloudError::invalid_input(&format!("排序 {other}"))),
        }
    }

    fn sort_expr(self, asc: bool) -> String {
        let direction = if asc { "asc" } else { "desc" };
        match self {
            Self::FileType => "file_type:asc".to_owned(),
            Self::UpdatedAt => format!("file_type:asc,updated_at:{direction}"),
            Self::Name => format!("file_type:asc,file_name:{direction}"),
        }
    }
}

/// 目录列举的条目过滤。接口没有稳定的「只看目录」参数，统一在客户端过滤。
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

    fn matches(self, is_dir: bool) -> bool {
        match self {
            Self::All => true,
            Self::Directories => is_dir,
            Self::Files => !is_dir,
        }
    }
}

/// 夸克目录里的一个条目。字段是核心内部约定，camelCase 输出给三端。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudEntry {
    pub id: String,
    pub parent_id: String,
    pub name: String,
    pub is_dir: bool,
    pub size: u64,
    pub category: i64,
    pub format_type: String,
    /// 毫秒时间戳（夸克返回 `updated_at` / `l_updated_at` / `updated_at_sec`）。
    pub updated_at: i64,
    pub created_at: i64,
    pub thumbnail: String,
}

/// 一页目录。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DirPage {
    /// 服务端返回的总条目数（不受 `filter` 影响）。
    pub total: u64,
    pub page: u32,
    pub size: u32,
    pub entries: Vec<CloudEntry>,
    pub has_more: bool,
    pub next_page: u32,
}

/// 播放直链 + 必须随请求发送的头部。
///
/// 自定义 `Debug`：`headers` 里有完整 Cookie，`url` 的 query 是签名，
/// 两者都不能进日志。
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PlayLink {
    pub url: String,
    pub headers: Vec<HttpHeader>,
    /// 夸克不返回直链有效期；`None` 表示未知。
    pub expires_in_seconds: Option<u64>,
    pub file_size: Option<u64>,
}

impl fmt::Debug for PlayLink {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let host = url::Url::parse(&self.url)
            .ok()
            .and_then(|url| url.host_str().map(str::to_owned));
        let header_names: Vec<&str> = self.headers.iter().map(|header| header.name.as_str()).collect();
        f.debug_struct("PlayLink")
            .field("host", &host)
            .field("headers", &header_names)
            .field("expires_in_seconds", &self.expires_in_seconds)
            .field("file_size", &self.file_size)
            .finish_non_exhaustive()
    }
}

impl Quark {
    /// 列一页目录。`fid` 根目录为 `"0"`；`page` 从 1 开始；`size` 会被夹到 1..=100。
    pub fn list_dir(
        &self,
        fid: &str,
        page: u32,
        size: u32,
        sort: QuarkSort,
        asc: bool,
        filter: EntryFilter,
    ) -> CloudResult<DirPage> {
        let fid = normalize_id(fid, "0")?;
        let page = page.max(1);
        let size = size.clamp(1, MAX_PAGE_SIZE);
        let url = format!(
            "{}/1/clouddrive/file/sort",
            self.http.options.endpoints.drive
        );
        let query = vec![
            ("pr", "ucpro".to_owned()),
            ("fr", "pc".to_owned()),
            ("uc_param_str", String::new()),
            ("pdir_fid", fid.clone()),
            ("_page", page.to_string()),
            ("_size", size.to_string()),
            ("_fetch_total", "1".to_owned()),
            ("_fetch_sub_dirs", "0".to_owned()),
            ("_sort", sort.sort_expr(asc)),
            ("fetch_all_file", "1".to_owned()),
            ("fetch_risk_file_name", "1".to_owned()),
        ];
        let value = self.api_json(Method::GET, &url, &query, None, true)?;
        parse_dir_page(&value, &fid, page, size, filter)
    }

    /// 拉完一个目录（按 100 条一页）。设置页数与条目硬上限，防止接口异常时
    /// 无限翻页；首版只给「外挂字幕所在目录」这类小目录用，不用于全盘扫描。
    pub fn list_all(&self, fid: &str, filter: EntryFilter) -> CloudResult<Vec<CloudEntry>> {
        const MAX_PAGES: u32 = 50;
        const MAX_ENTRIES: usize = 5_000;
        let mut entries = Vec::new();
        let mut page = 1u32;
        loop {
            let result = self.list_dir(fid, page, MAX_PAGE_SIZE, QuarkSort::UpdatedAt, false, filter)?;
            entries.extend(result.entries);
            if entries.len() > MAX_ENTRIES {
                return Err(CloudError::new(
                    CloudErrorKind::TooLarge,
                    format!("夸克目录条目超过 {MAX_ENTRIES} 条上限"),
                ));
            }
            if !result.has_more {
                break;
            }
            if page >= MAX_PAGES {
                return Err(CloudError::new(
                    CloudErrorKind::TooLarge,
                    format!("夸克目录超过 {MAX_PAGES} 页上限"),
                ));
            }
            page = result.next_page.max(page + 1);
        }
        Ok(entries)
    }

    /// 取播放直链。返回的 `headers` 使用取链那一刻的 Cookie 快照。
    pub fn play_url(&self, fid: &str) -> CloudResult<PlayLink> {
        let fid = normalize_id(fid, "")?;
        if fid.is_empty() {
            return Err(CloudError::invalid_input("fid"));
        }
        let snapshot = self.cookie_snapshot()?;
        let url = format!(
            "{}/1/clouddrive/file/download",
            self.http.options.endpoints.drive
        );
        let query = vec![
            ("pr", "ucpro".to_owned()),
            ("fr", "pc".to_owned()),
            ("uc_param_str", String::new()),
        ];
        let body = json!({ "fids": [fid] });
        let response = self.send(Some(snapshot.as_str()), || {
            self.http.api.post(&url).query(&query).json(&body)
        })?;
        self.merge_response_cookies(&response);
        let value = self.read_json(response, true)?;
        let download = self.resolve_download_url(&value)?;
        trusted_quark_url(&download)?;

        let headers = vec![
            HttpHeader {
                name: "User-Agent".to_owned(),
                value: self.http.options.user_agent.clone(),
            },
            HttpHeader {
                name: "Referer".to_owned(),
                value: REFERER_QUARK.to_owned(),
            },
            HttpHeader {
                // 直链随行的 Cookie 头要交给播放器使用，解包为明文 String
                // （与 export_cookie 同理，属产品需求、不在清零范围）；
                // 函数内的快照副本（评审 #13 的 cookie_snapshot 包装）
                // 在作用域结束时清零。
                name: "Cookie".to_owned(),
                value: snapshot.to_string(),
            },
        ];
        Ok(PlayLink {
            url: download,
            headers,
            expires_in_seconds: None,
            file_size: None,
        })
    }

    fn resolve_download_url(&self, value: &Value) -> CloudResult<String> {
        if let Some(url) = direct_download_url(value.get("data")) {
            return Ok(url);
        }
        let data = value
            .get("data")
            .and_then(Value::as_object)
            .ok_or_else(|| provider_changed("夸克下载响应缺少 data"))?;
        let task_id = non_empty_str(data.get("task_id"));
        if let Some(task_id) = task_id {
            return self.poll_task(&task_id);
        }
        Err(provider_changed(
            "夸克下载响应既没有 download_url 也没有 task_id",
        ))
    }

    fn poll_task(&self, task_id: &str) -> CloudResult<String> {
        let url = format!("{}/1/clouddrive/task", self.http.options.endpoints.drive);
        let attempts = self.http.options.task_poll_attempts.max(1);
        for attempt in 0..attempts {
            let query = vec![
                ("pr", "ucpro".to_owned()),
                ("fr", "pc".to_owned()),
                ("uc_param_str", String::new()),
                ("task_id", task_id.to_owned()),
                ("retry_index", "0".to_owned()),
            ];
            let value = self.api_json(Method::GET, &url, &query, None, true)?;
            let data = value
                .get("data")
                .and_then(Value::as_object)
                .ok_or_else(|| provider_changed("夸克任务响应缺少 data"))?;
            match json_i64(data.get("status")) {
                Some(2) => {
                    return task_download_url(data)
                        .ok_or_else(|| provider_changed("夸克下载任务完成但没有 download_url"));
                }
                Some(3) => {
                    return Err(provider_changed("夸克下载任务失败（status=3）"));
                }
                _ => {}
            }
            if attempt + 1 < attempts {
                std::thread::sleep(self.http.options.task_poll_interval);
            }
        }
        Err(CloudError::new(
            CloudErrorKind::Timeout,
            "夸克下载链接准备超时",
        ))
    }
}

fn parse_dir_page(
    value: &Value,
    fid: &str,
    page: u32,
    size: u32,
    filter: EntryFilter,
) -> CloudResult<DirPage> {
    let data = value
        .get("data")
        .and_then(Value::as_object)
        .ok_or_else(|| provider_changed("夸克列表响应缺少 data"))?;
    let list = data.get("list").and_then(Value::as_array);
    let raw_count = list.map(Vec::len).unwrap_or(0);
    let total = value
        .get("metadata")
        .and_then(|metadata| json_u64(metadata.get("_total")))
        .or_else(|| json_u64(data.get("_total")))
        .or_else(|| {
            value
                .get("metadata")
                .and_then(|metadata| json_u64(metadata.get("total")))
        })
        .unwrap_or(raw_count as u64);
    let mut entries = Vec::new();
    if let Some(list) = list {
        for item in list {
            if let Some(entry) = parse_entry(item, fid) {
                if filter.matches(entry.is_dir) {
                    entries.push(entry);
                }
            }
        }
    }
    let consumed = u64::from(page) * u64::from(size);
    let has_more = if total > 0 {
        consumed < total
    } else {
        raw_count as u32 == size
    };
    Ok(DirPage {
        total,
        page,
        size,
        entries,
        has_more,
        next_page: if has_more { page.saturating_add(1) } else { page },
    })
}

fn parse_entry(item: &Value, parent: &str) -> Option<CloudEntry> {
    let map = item.as_object()?;
    let id = json_scalar(map.get("fid")).filter(|value| !value.is_empty())?;
    let name = map
        .get("file_name")
        .and_then(|value| json_scalar(Some(value)))
        .unwrap_or_default();
    let is_dir = match json_bool(map.get("file")) {
        Some(file) => !file,
        None => match json_bool(map.get("dir")) {
            Some(dir) => dir,
            None => json_i64(map.get("file_type")) == Some(0),
        },
    };
    let updated_at = best_timestamp(
        map,
        &["l_updated_at", "updated_at"],
        &["updated_at_sec"],
    );
    let created_at = best_timestamp(
        map,
        &["l_created_at", "created_at"],
        &["created_at_sec"],
    );
    Some(CloudEntry {
        id,
        parent_id: json_scalar(map.get("pdir_fid"))
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| parent.to_owned()),
        name: decode_html_entities(&name),
        is_dir,
        size: json_u64(map.get("size")).unwrap_or(0),
        category: json_i64(map.get("category")).unwrap_or(0),
        format_type: json_str(map.get("format_type"))
            .unwrap_or("")
            .to_owned(),
        updated_at,
        created_at,
        thumbnail: json_str(map.get("thumbnail"))
            .unwrap_or("")
            .to_owned(),
    })
}

fn best_timestamp(map: &Map<String, Value>, millis: &[&str], seconds: &[&str]) -> i64 {
    for key in millis {
        if let Some(value) = json_i64(map.get(*key)).filter(|value| *value > 0) {
            return value;
        }
    }
    for key in seconds {
        if let Some(value) = json_i64(map.get(*key)).filter(|value| *value > 0) {
            return value.saturating_mul(1_000);
        }
    }
    0
}

fn direct_download_url(data: Option<&Value>) -> Option<String> {
    let data = data?;
    if let Some(items) = data.as_array() {
        return first_download_url(items);
    }
    let map = data.as_object()?;
    if let Some(url) = non_empty_str(map.get("download_url")) {
        return Some(url);
    }
    if let Some(url) = map
        .get("data")
        .and_then(Value::as_array)
        .and_then(|items| first_download_url(items))
    {
        return Some(url);
    }
    map.get("task_resp")
        .and_then(|task| task.get("data"))
        .and_then(Value::as_array)
        .and_then(|items| first_download_url(items))
}

fn task_download_url(data: &Map<String, Value>) -> Option<String> {
    if let Some(url) = non_empty_str(data.get("download_url")) {
        return Some(url);
    }
    if let Some(url) = data
        .get("data")
        .and_then(Value::as_array)
        .and_then(|items| first_download_url(items))
    {
        return Some(url);
    }
    data.get("task_resp")
        .and_then(|task| task.get("data"))
        .and_then(Value::as_array)
        .and_then(|items| first_download_url(items))
}

fn first_download_url(items: &[Value]) -> Option<String> {
    items
        .iter()
        .find_map(|item| non_empty_str(item.get("download_url")))
}

fn non_empty_str(value: Option<&Value>) -> Option<String> {
    json_str(value)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(str::to_owned)
}

fn normalize_id(raw: &str, default: &str) -> CloudResult<String> {
    let value = raw.trim();
    if value.is_empty() {
        return Ok(default.to_owned());
    }
    if value.len() > 128 || value.chars().any(|ch| ch.is_control() || ch.is_whitespace()) {
        return Err(CloudError::invalid_input("fid"));
    }
    Ok(value.to_owned())
}

/// 夸克会把文件名做 HTML 转义（`A&amp;B`），展示前要还原。
pub(crate) fn decode_html_entities(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(position) = rest.find('&') {
        out.push_str(&rest[..position]);
        let after = &rest[position + 1..];
        let end = after
            .char_indices()
            .take(16)
            .find(|(_, ch)| *ch == ';')
            .map(|(index, _)| index);
        if let Some(end) = end {
            let entity = &after[..end];
            if let Some(ch) = decode_entity(entity) {
                out.push(ch);
                rest = &after[end + 1..];
                continue;
            }
        }
        out.push('&');
        rest = after;
    }
    out.push_str(rest);
    out
}

fn decode_entity(entity: &str) -> Option<char> {
    let lower = entity.to_ascii_lowercase();
    let direct = match lower.as_str() {
        "amp" => Some('&'),
        "lt" => Some('<'),
        "gt" => Some('>'),
        "quot" => Some('"'),
        "apos" => Some('\''),
        "nbsp" => Some('\u{a0}'),
        _ => None,
    };
    if direct.is_some() {
        return direct;
    }
    if let Some(hex) = lower.strip_prefix("#x") {
        return u32::from_str_radix(hex, 16).ok().and_then(char::from_u32);
    }
    if let Some(decimal) = lower.strip_prefix('#') {
        return decimal.parse::<u32>().ok().and_then(char::from_u32);
    }
    None
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::time::Duration;

    use super::*;
    use crate::cloud::test_http::{MockServer, Reply};
    use crate::cloud::quark::{Credential, QuarkEndpoints, QuarkOptions};
    use crate::cloud::{RateLimiter, RetryPolicy};
    use std::sync::atomic::{AtomicBool, Ordering};

    fn options(server: &MockServer) -> QuarkOptions {
        QuarkOptions {
            endpoints: QuarkEndpoints {
                uop: server.base().to_owned(),
                pan: server.base().to_owned(),
                drive: server.base().to_owned(),
            },
            retry: RetryPolicy {
                max_attempts: 1,
                base_delay: Duration::from_millis(1),
                max_delay: Duration::from_millis(2),
            },
            limiter: Some(Arc::new(RateLimiter::unlimited())),
            timeout: Duration::from_secs(5),
            connect_timeout: Duration::from_secs(2),
            task_poll_interval: Duration::from_millis(1),
            ..Default::default()
        }
    }

    fn client(server: &MockServer) -> Quark {
        Quark::with_credential(
            Credential::parse("__puus=old; __pus=keep; __uid=42").unwrap(),
            options(server),
        )
        .unwrap()
    }

    fn list_body(total: u64, entries: &str) -> String {
        format!(
            r#"{{"status":200,"code":0,"message":"ok","data":{{"list":[{entries}]}},"metadata":{{"_total":{total},"_page":1,"_size":100}}}}"#
        )
    }

    fn entry(fid: &str, name: &str, is_file: bool) -> String {
        format!(
            r#"{{"fid":"{fid}","pdir_fid":"0","file_name":"{name}","file":{is_file},"size":123,"category":1,"format_type":"video/x-matroska","updated_at":1765000000000}}"#
        )
    }

    #[test]
    fn list_dir_parses_entries_and_query() {
        let body = list_body(
            2,
            &format!(
                r#"{},{}"#,
                r#"{"fid":"dir-1","pdir_fid":"0","file_name":"电影 &amp; 剧集","file":false,"updated_at":1765000000000}"#,
                r#"{"fid":"file-1","pdir_fid":"0","file_name":"A&amp;B.mkv","file":true,"size":123456789,"category":1,"format_type":"video/x-matroska","thumbnail":"https://thumb.quark.cn/x","updated_at_sec":1765000000}"#
            ),
        );
        let server = MockServer::start(vec![Reply::json(200, &body)]);
        let page = client(&server)
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap();
        assert_eq!(page.total, 2);
        assert_eq!(page.page, 1);
        assert!(!page.has_more);
        assert_eq!(page.entries.len(), 2);
        assert_eq!(page.entries[0].name, "电影 & 剧集");
        assert!(page.entries[0].is_dir);
        assert_eq!(page.entries[1].name, "A&B.mkv");
        assert!(!page.entries[1].is_dir);
        assert_eq!(page.entries[1].size, 123456789);
        assert_eq!(page.entries[1].updated_at, 1765000000000);
        assert_eq!(page.entries[1].thumbnail, "https://thumb.quark.cn/x");
        let request = &server.requests()[0];
        assert_eq!(request.method, "GET");
        assert!(request.path.starts_with("/1/clouddrive/file/sort?"));
        assert!(request.path.contains("pdir_fid=0"));
        assert!(request.path.contains("_page=1"));
        assert!(request.path.contains("_size=100"));
        assert!(request.path.contains("_sort=file_type%3Aasc%2Cupdated_at%3Adesc")
            || request.path.contains("_sort=file_type:asc,updated_at:desc"));
        assert!(request.path.contains("pr=ucpro"));
        assert!(request.path.contains("fr=pc"));
        assert!(request.headers["cookie"].contains("__puus=old"));
        assert!(request.headers["referer"].starts_with("https://pan.quark.cn"));
        assert!(request.headers["user-agent"].contains("quark-cloud-drive"));
    }

    #[test]
    fn list_dir_pagination_filter_and_empty() {
        let body = list_body(250, &format!("{},{}", entry("d1", "dir", false), entry("f1", "file", true)));
        let server = MockServer::start(vec![
            Reply::json(200, &body),
            Reply::json(200, &body),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[]},"metadata":{"_total":0}}"#,
            ),
        ]);
        let client = client(&server);
        let page = client
            .list_dir("0", 2, 100, QuarkSort::Name, true, EntryFilter::All)
            .unwrap();
        assert_eq!(page.total, 250);
        assert!(page.has_more);
        assert_eq!(page.next_page, 3);
        assert!(server.requests()[0].path.contains("_sort=file_type%3Aasc%2Cfile_name%3Aasc")
            || server.requests()[0].path.contains("_sort=file_type:asc,file_name:asc"));

        let files = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::Files)
            .unwrap();
        assert_eq!(files.entries.len(), 1);
        assert_eq!(files.entries[0].id, "f1");
        assert_eq!(files.total, 250);

        let empty = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap();
        assert!(empty.entries.is_empty());
        assert!(!empty.has_more);
    }

    #[test]
    fn list_all_walks_pages_with_cap() {
        let mut first = Vec::new();
        for index in 0..100 {
            first.push(entry(&format!("f{index}"), &format!("file{index}"), true));
        }
        let mut second = Vec::new();
        for index in 100..150 {
            second.push(entry(&format!("f{index}"), &format!("file{index}"), true));
        }
        let first_body = list_body(150, &first.join(","));
        let second_body = list_body(150, &second.join(","));
        let server = MockServer::start(vec![
            Reply::json(200, &first_body),
            Reply::json(200, &second_body),
        ]);
        let entries = client(&server)
            .list_all("0", EntryFilter::All)
            .unwrap();
        assert_eq!(entries.len(), 150);
        assert_eq!(server.requests().len(), 2);
        assert!(server.requests()[1].path.contains("_page=2"));
    }

    #[test]
    fn play_url_direct_uses_cookie_snapshot() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"status":200,"code":0,"data":[{"fid":"f1","download_url":"https://cdn.quark.cn/file?sign=abc"}]}"#,
        )
        .with_headers(&[("Set-Cookie", "__puus=rotated; Path=/")])]);
        let client = client(&server);
        let link = client.play_url("f1").unwrap();
        assert_eq!(link.url, "https://cdn.quark.cn/file?sign=abc");
        let cookie = link
            .headers
            .iter()
            .find(|header| header.name == "Cookie")
            .unwrap();
        assert!(cookie.value.contains("__puus=old"));
        assert!(link
            .headers
            .iter()
            .any(|header| header.name == "User-Agent" && header.value.contains("quark-cloud-drive")));
        assert!(link
            .headers
            .iter()
            .any(|header| header.name == "Referer" && header.value == "https://pan.quark.cn/"));
        let request = &server.requests()[0];
        assert_eq!(request.method, "POST");
        assert!(request.path.starts_with("/1/clouddrive/file/download?"));
        assert!(request.body.contains("\"fids\":[\"f1\"]"));
        assert!(request.headers["cookie"].contains("__puus=old"));
        // 响应轮换后的 Cookie 留给下一次 API 调用，不回填到已签发的直链头里。
        assert!(client.take_updated_cookie().unwrap().contains("__puus=rotated"));
        assert!(client.export_cookie().unwrap().contains("__puus=rotated"));
        let debug = format!("{link:?}");
        assert!(!debug.contains("sign=abc"));
        assert!(!debug.contains("__puus"));
    }

    #[test]
    fn play_url_polls_task_until_ready() {
        let server = MockServer::start(vec![
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"task_id":"task-1","task_sync":false}}"#,
            ),
            Reply::json(200, r#"{"status":200,"code":0,"data":{"status":1}}"#),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"status":2,"download_url":"https://pds.quark.cn/done"}}"#,
            ),
        ]);
        let link = client(&server).play_url("f1").unwrap();
        assert_eq!(link.url, "https://pds.quark.cn/done");
        let requests = server.requests();
        assert_eq!(requests.len(), 3);
        assert!(requests[1].path.starts_with("/1/clouddrive/task?"));
        assert!(requests[1].path.contains("task_id=task-1"));
        assert!(requests[1].path.contains("retry_index=0"));
    }

    #[test]
    fn play_url_accepts_inline_task_response() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"status":200,"code":0,"data":{"task_sync":true,"task_resp":{"data":[{"download_url":"https://pds.quark.cn/inline"}]}}}"#,
        )]);
        let link = client(&server).play_url("f1").unwrap();
        assert_eq!(link.url, "https://pds.quark.cn/inline");
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn play_url_task_failure_and_timeout() {
        let server = MockServer::start(vec![
            Reply::json(200, r#"{"status":200,"code":0,"data":{"task_id":"task-1"}}"#),
            Reply::json(200, r#"{"status":200,"code":0,"data":{"status":3}}"#),
        ]);
        let error = client(&server).play_url("f1").unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");

        let server = MockServer::start(vec![
            Reply::json(200, r#"{"status":200,"code":0,"data":{"task_id":"task-2"}}"#),
            Reply::json(200, r#"{"status":200,"code":0,"data":{"status":1}}"#),
        ]);
        let mut opts = options(&server);
        opts.task_poll_attempts = 1;
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            opts,
        )
        .unwrap();
        let error = client.play_url("f1").unwrap_err();
        assert_eq!(error.code(), "TIMEOUT");
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn play_url_rejects_untrusted_hosts() {
        for url in [
            "https://evil.test/file",
            "http://cdn.quark.cn/file",
            "https://quark.cn.evil.test/file",
        ] {
            let server = MockServer::start(vec![Reply::json(
                200,
                &format!(
                    r#"{{"status":200,"code":0,"data":[{{"download_url":"{url}"}}]}}"#
                ),
            )]);
            let error = client(&server).play_url("f1").unwrap_err();
            assert_eq!(error.code(), "PROVIDER_CHANGED", "{url}");
        }
    }

    #[test]
    fn retries_429_and_5xx_then_succeeds() {
        let body = list_body(0, "");
        let server = MockServer::start(vec![
            Reply::text(429, "slow down"),
            Reply::text(503, "unavailable"),
            Reply::json(200, &body),
        ]);
        let mut opts = options(&server);
        opts.retry.max_attempts = 3;
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            opts,
        )
        .unwrap();
        let page = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap();
        assert_eq!(page.total, 0);
        assert_eq!(server.requests().len(), 3);
    }

    #[test]
    fn stops_after_retry_limit() {
        let server = MockServer::start(vec![
            Reply::text(500, "boom"),
            Reply::text(500, "boom"),
            Reply::text(500, "boom"),
        ]);
        let mut opts = options(&server);
        opts.retry.max_attempts = 3;
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "NETWORK_UNAVAILABLE");
        assert!(error.is_retryable());
        assert_eq!(server.requests().len(), 3);
    }

    #[test]
    fn http_429_penalizes_the_real_limiter() {
        // 真实限速器（非 unlimited）：429 分支应触发 penalize 冷却，之后的
        // acquire 必须被压住。quark 集成测试此前全用 RateLimiter::unlimited()，
        // penalize 生产参数路径零覆盖——冷却失效（旧 bug：冷却写在 `last` 里
        // 被 acquire 覆盖）正是这样漏网的。
        let limiter = Arc::new(RateLimiter::new(2.0, 4.0));
        let server = MockServer::start(vec![Reply::text(429, "slow down")]);
        let mut opts = options(&server);
        opts.limiter = Some(limiter.clone());
        opts.retry.max_attempts = 1;
        let client = Quark::with_credential(
            Credential::parse("__puus=old; __pus=keep").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RATE_LIMITED");
        assert_eq!(error.api_code(), Some(429));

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
    fn http_429_exhausts_attempts_and_returns_rate_limited() {
        // 连续 429 直到 max_attempts：返回 RATE_LIMITED 且保留 HTTP 429 的
        // api_code（评审 #8：原实现丢 api_code），重试次数正好用满。
        let server = MockServer::start(vec![
            Reply::text(429, "slow down"),
            Reply::text(429, "slow down"),
            Reply::text(429, "slow down"),
        ]);
        let mut opts = options(&server);
        opts.retry.max_attempts = 3;
        let client = Quark::with_credential(
            Credential::parse("__puus=old; __pus=keep").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RATE_LIMITED");
        assert_eq!(error.api_code(), Some(429));
        assert_eq!(server.requests().len(), 3);
    }

    #[test]
    fn http_429_drain_stops_at_size_limit() {
        // 超大正文的 429：排空在 max_json_bytes 处停手（原实现 response.bytes()
        // 无界读入内存），不影响重试衔接与最终错误。
        let body = "x".repeat(64 * 1024);
        let server = MockServer::start(vec![
            Reply::text(429, &body),
            Reply::text(429, &body),
        ]);
        let mut opts = options(&server);
        opts.max_json_bytes = 1024;
        opts.retry.max_attempts = 2;
        let client = Quark::with_credential(
            Credential::parse("__puus=old; __pus=keep").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RATE_LIMITED");
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn http_5xx_drain_stops_at_size_limit() {
        // 超大正文的 5xx：同样走有界排空，重试耗尽后返回服务不可用。
        let body = "x".repeat(64 * 1024);
        let server = MockServer::start(vec![
            Reply::text(503, &body),
            Reply::text(503, &body),
        ]);
        let mut opts = options(&server);
        opts.max_json_bytes = 1024;
        opts.retry.max_attempts = 2;
        let client = Quark::with_credential(
            Credential::parse("__puus=old; __pus=keep").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "NETWORK_UNAVAILABLE");
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn timeout_oversize_and_non_json_are_classified() {
        let server = MockServer::start(vec![Reply::json(200, "{}").delayed(Duration::from_millis(300))]);
        let mut opts = options(&server);
        opts.timeout = Duration::from_millis(50);
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "TIMEOUT");

        let big = format!("{{\"status\":200,\"code\":0,\"data\":\"{}\"}}", "x".repeat(200));
        let server = MockServer::start(vec![Reply::json(200, &big)]);
        let mut opts = options(&server);
        opts.max_json_bytes = 32;
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RESPONSE_TOO_LARGE");

        let server = MockServer::start(vec![Reply::text(200, "not json")]);
        let error = client_for(&server)
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");
    }

    fn client_for(server: &MockServer) -> Quark {
        Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            options(server),
        )
        .unwrap()
    }

    #[test]
    fn auth_and_risk_errors_are_not_retried() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"status":401,"code":31001,"message":"未登录"}"#,
        )]);
        let mut opts = options(&server);
        opts.retry.max_attempts = 3;
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            opts,
        )
        .unwrap();
        let error = client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "AUTH_EXPIRED");
        assert_eq!(server.requests().len(), 1);

        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"status":200,"code":999,"message":"触发风控"}"#,
        )]);
        let error = client_for(&server)
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap_err();
        assert_eq!(error.code(), "RISK_CONTROL");
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn cookie_rotation_updates_next_request() {
        let body = list_body(0, "");
        let server = MockServer::start(vec![
            Reply::json(200, &body).with_headers(&[("Set-Cookie", "__puus=new; Path=/; HttpOnly")]),
            Reply::json(200, &body),
        ]);
        let client = client(&server);
        client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap();
        client
            .list_dir("0", 1, 100, QuarkSort::UpdatedAt, false, EntryFilter::All)
            .unwrap();
        let requests = server.requests();
        assert!(requests[0].headers["cookie"].contains("__puus=old"));
        assert!(requests[1].headers["cookie"].contains("__puus=new"));
    }

    #[test]
    fn call_entry_point_lists_and_validates() {
        let server = MockServer::start(vec![Reply::json(200, &list_body(0, ""))]);
        let client = client(&server);
        let value: Value = serde_json::from_str(
            &client
                .call("list_dir", r#"{"fid":"0","page":1,"size":50,"filter":"files"}"#)
                .unwrap(),
        )
        .unwrap();
        assert_eq!(value["total"], 0);
        assert_eq!(value["size"], 50);
        assert_eq!(
            client.call("list_dir", r#"{"sort":"bogus"}"#).unwrap_err().code(),
            "INVALID_ARGUMENT"
        );
        assert_eq!(
            client.call("play_url", r#"{"fid":"  "}"#).unwrap_err().code(),
            "INVALID_ARGUMENT"
        );
    }

    #[test]
    fn html_entities_decode() {
        assert_eq!(decode_html_entities("A&amp;B"), "A&B");
        assert_eq!(decode_html_entities("&lt;tag&gt;.mkv"), "<tag>.mkv");
        assert_eq!(decode_html_entities("&#39;quoted&#39;"), "'quoted'");
        assert_eq!(decode_html_entities("&#x1F600;"), "\u{1F600}");
        assert_eq!(decode_html_entities("plain &unknown; text"), "plain &unknown; text");
    }

    #[test]
    fn sort_and_filter_parse() {
        assert_eq!(QuarkSort::from_str("name").unwrap(), QuarkSort::Name);
        assert_eq!(QuarkSort::from_str("file_type").unwrap(), QuarkSort::FileType);
        assert_eq!(EntryFilter::from_str("dirs").unwrap(), EntryFilter::Directories);
        assert!(QuarkSort::from_str("size").is_err());
        assert!(EntryFilter::from_str("videos").is_err());
    }
}
