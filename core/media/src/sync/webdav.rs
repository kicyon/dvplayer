//! 最小 WebDAV 客户端：PROPFIND / GET / PUT / MKCOL / DELETE + Basic 鉴权。
//!
//! 不用 MOVE / COPY / LOCK / PROPPATCH：这些方法在 Alist、部分 Apache/nginx
//! 组合上行为不一致，内容寻址方案不需要它们。
//!
//! ETag 策略：
//! - 强 ETag：manifest 更新带 `If-Match`，首次写带 `If-None-Match: *`；
//! - 弱 ETag：不使用条件写（弱 ETag 不能做强比较），靠写后读回校验；
//! - 无 ETag：同弱 ETag；
//! - verify：服务器忽略/拒绝条件头时，退化为无条件写 + 读回校验。

use std::collections::BTreeMap;

use quick_xml::events::Event;
use quick_xml::Reader;
use serde::Serialize;
use url::Url;

use super::http::{
    self, BasicAuth, HttpClient, HttpRequest, RequestBudget, ERROR_BODY_LIMIT,
};
use super::{ErrorCode, SyncError};

pub const MANIFEST_REL: &str = "sync/v1/manifest.json";
pub const BLOBS_DIR: &str = "sync/v1/blobs";
pub const PROPFIND_LIMIT: usize = 512 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum EtagMode {
    Strong,
    Weak,
    None,
    Verify,
}

impl EtagMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Strong => "strong",
            Self::Weak => "weak",
            Self::None => "none",
            Self::Verify => "verify",
        }
    }

    pub fn from_str(value: &str) -> Self {
        match value {
            "strong" => Self::Strong,
            "weak" => Self::Weak,
            "none" => Self::None,
            "verify" => Self::Verify,
            _ => Self::Strong,
        }
    }

    /// 条件写只在强 ETag 下可用。
    pub fn conditional(self) -> bool {
        matches!(self, Self::Strong)
    }
}

#[derive(Clone, Debug, Default)]
pub struct DavEntry {
    pub href: String,
    pub is_dir: bool,
    pub etag: String,
    pub size: Option<u64>,
    pub modified: Option<String>,
}

#[derive(Clone, Debug, Default)]
pub struct PropfindResult {
    pub status: u16,
    pub etag: String,
    pub entries: Vec<DavEntry>,
}

#[derive(Clone, Debug)]
pub struct GetFile {
    pub status: u16,
    pub etag: String,
    pub body: Vec<u8>,
}

#[derive(Clone, Debug, Default)]
pub struct PutFile {
    pub status: u16,
    pub etag: String,
}

#[derive(Clone, Debug, Default)]
pub struct OptionsResult {
    pub status: u16,
    pub allow: String,
}

#[derive(Clone, Debug)]
pub enum PutCondition {
    None,
    IfMatch(String),
    IfNoneMatchStar,
}

pub struct WebDavClient {
    base: Url,
    http: HttpClient,
    auth: BasicAuth,
    preemptive: bool,
    pub etag_mode: EtagMode,
    pub budget: RequestBudget,
    /// HTTP 下第一次 401 之后记住挑战，后续请求直接带 Basic，避免每个请求
    /// 都多一次匿名往返（也防止把小请求预算耗尽）。
    auth_learned: bool,
}

impl WebDavClient {
    /// 校验并规范化用户的 WebDAV 基地址。
    pub fn normalize_base(base_url: &str, allow_http: bool) -> Result<Url, SyncError> {
        let trimmed = base_url.trim();
        if trimmed.is_empty() {
            return Err(SyncError::not_configured("WebDAV 地址为空"));
        }
        let mut url = Url::parse(trimmed).map_err(|_| SyncError::invalid_argument("WebDAV 地址无效"))?;
        if !matches!(url.scheme(), "http" | "https") || url.host_str().is_none() {
            return Err(SyncError::invalid_argument("WebDAV 地址必须是 HTTP(S)"));
        }
        if !url.username().is_empty() || url.password().is_some() {
            return Err(SyncError::invalid_argument("地址里不能带用户名或密码"));
        }
        if url.query().is_some() || url.fragment().is_some() {
            return Err(SyncError::invalid_argument("WebDAV 地址不能带查询串"));
        }
        if url.scheme() == "http" && !allow_http {
            return Err(SyncError::new(
                ErrorCode::UnsafeUrl,
                "HTTP 会明文发送凭据，请使用 HTTPS 或显式允许不加密连接",
            ));
        }
        let path = url.path().trim_end_matches('/').to_owned();
        url.set_path(if path.is_empty() { "/" } else { &path });
        url.set_query(None);
        url.set_fragment(None);
        Ok(url)
    }

    pub fn new(
        base: Url,
        auth: BasicAuth,
        etag_mode: EtagMode,
        allow_self_signed: bool,
        budget: RequestBudget,
    ) -> Result<Self, SyncError> {
        let preemptive = base.scheme() == "https";
        let http = HttpClient::new(allow_self_signed)?;
        Ok(Self { base, http, auth, preemptive, etag_mode, budget, auth_learned: false })
    }

    /// 测试用：可注入短超时/快速重试。
    pub fn with_client(
        base: Url,
        auth: BasicAuth,
        etag_mode: EtagMode,
        http: HttpClient,
        budget: RequestBudget,
    ) -> Self {
        let preemptive = base.scheme() == "https";
        Self { base, http, auth, preemptive, etag_mode, budget, auth_learned: false }
    }

    pub fn base(&self) -> &Url {
        &self.base
    }

    pub fn budget_mut(&mut self) -> &mut RequestBudget {
        &mut self.budget
    }

    fn url_for(&self, relative: &str) -> Result<Url, SyncError> {
        if relative.is_empty() {
            return Ok(self.base.clone());
        }
        let mut url = self.base.clone();
        let base_path = self.base.path().trim_end_matches('/');
        let mut path = String::with_capacity(base_path.len() + relative.len() + 1);
        path.push_str(base_path);
        for segment in relative.split('/') {
            path.push('/');
            path.push_str(&encode_segment(segment)?);
        }
        url.set_path(&path);
        Ok(url)
    }

    pub fn get_optional(&mut self, relative: &str, limit: usize) -> Result<Option<GetFile>, SyncError> {
        let url = self.url_for(relative)?;
        let response = self.http.send(
            HttpRequest {
                method: "GET",
                url,
                headers: vec![],
                body: None,
                limit,
                auth: Some(&self.auth),
                preemptive_auth: self.preemptive || self.auth_learned,
                follow_redirects: true,
                idempotent: true,
            },
            &mut self.budget,
        )?;
        self.auth_learned = true;
        match response.status {
            200..=203 => {
                self.observe_etag(response.etag());
                Ok(Some(GetFile {
                    status: response.status,
                    etag: response.etag(),
                    body: response.body,
                }))
            }
            404 => Ok(None),
            _ => Err(status_to_error(response.status)),
        }
    }

    pub fn get(&mut self, relative: &str, limit: usize) -> Result<GetFile, SyncError> {
        self.get_optional(relative, limit)?
            .ok_or_else(|| SyncError::new(ErrorCode::RemoteMissing, "远端文件不存在"))
    }

    pub fn put(
        &mut self,
        relative: &str,
        body: &[u8],
        condition: PutCondition,
        idempotent: bool,
    ) -> Result<PutFile, SyncError> {
        let url = self.url_for(relative)?;
        let mut headers = Vec::new();
        match condition {
            PutCondition::None => {}
            PutCondition::IfMatch(etag) => {
                if !etag.is_empty() {
                    headers.push(("If-Match".to_owned(), etag));
                }
            }
            PutCondition::IfNoneMatchStar => {
                headers.push(("If-None-Match".to_owned(), "*".to_owned()));
            }
        }
        let response = self.http.send(
            HttpRequest {
                method: "PUT",
                url,
                headers,
                body: Some(body),
                limit: ERROR_BODY_LIMIT,
                auth: Some(&self.auth),
                preemptive_auth: self.preemptive || self.auth_learned,
                // 写请求不自动跟随重定向：跳到另一路径可能写错位置。
                follow_redirects: false,
                idempotent,
            },
            &mut self.budget,
        )?;
        self.auth_learned = true;
        Ok(PutFile { status: response.status, etag: response.etag() })
    }

    /// 只在目录缺失时补建：正常同步不会每轮都发 MKCOL。
    pub fn put_with_dirs(
        &mut self,
        relative: &str,
        body: &[u8],
        condition: PutCondition,
        idempotent: bool,
    ) -> Result<PutFile, SyncError> {
        let first = self.put(relative, body, condition.clone(), idempotent)?;
        if matches!(first.status, 404 | 409) {
            self.ensure_parent(relative)?;
            return self.put(relative, body, condition, idempotent);
        }
        Ok(first)
    }

    pub fn mkcol(&mut self, relative: &str) -> Result<u16, SyncError> {
        let url = self.url_for(relative)?;
        let response = self.http.send(
            HttpRequest {
                method: "MKCOL",
                url,
                headers: vec![],
                body: None,
                limit: ERROR_BODY_LIMIT,
                auth: Some(&self.auth),
                preemptive_auth: self.preemptive || self.auth_learned,
                follow_redirects: false,
                idempotent: true,
            },
            &mut self.budget,
        )?;
        self.auth_learned = true;
        Ok(response.status)
    }

    fn ensure_parent(&mut self, relative: &str) -> Result<(), SyncError> {
        let mut prefix = String::new();
        let segments = relative.split('/').collect::<Vec<_>>();
        for segment in segments.iter().take(segments.len().saturating_sub(1)) {
            if segment.is_empty() {
                continue;
            }
            if !prefix.is_empty() {
                prefix.push('/');
            }
            prefix.push_str(segment);
            let status = self.mkcol(&prefix)?;
            match status {
                200 | 201 | 204 | 405 => {}
                401 | 403 => return Err(SyncError::new(ErrorCode::AuthFailed, "没有写入权限")),
                507 => return Err(SyncError::new(ErrorCode::NoSpace, "远端空间不足")),
                409 | 404 => {
                    // 父目录也缺失：循环会按顺序继续建上一级。
                }
                _ => return Err(status_to_error(status)),
            }
        }
        Ok(())
    }

    pub fn delete(&mut self, relative: &str) -> Result<u16, SyncError> {
        let url = self.url_for(relative)?;
        let response = self.http.send(
            HttpRequest {
                method: "DELETE",
                url,
                headers: vec![],
                body: None,
                limit: ERROR_BODY_LIMIT,
                auth: Some(&self.auth),
                preemptive_auth: self.preemptive || self.auth_learned,
                follow_redirects: false,
                idempotent: true,
            },
            &mut self.budget,
        )?;
        self.auth_learned = true;
        Ok(response.status)
    }

    pub fn propfind(&mut self, relative: &str, depth: u8) -> Result<PropfindResult, SyncError> {
        let url = self.url_for(relative)?;
        let response = self.http.send(
            HttpRequest {
                method: "PROPFIND",
                url,
                headers: vec![
                    ("Depth".to_owned(), depth.to_string()),
                    ("Content-Type".to_owned(), "application/xml; charset=utf-8".to_owned()),
                ],
                body: Some(b"<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><resourcetype/><getetag/><getcontentlength/><getlastmodified/></prop></propfind>"),
                limit: PROPFIND_LIMIT,
                auth: Some(&self.auth),
                preemptive_auth: self.preemptive || self.auth_learned,
                follow_redirects: true,
                idempotent: true,
            },
            &mut self.budget,
        )?;
        self.auth_learned = true;
        if response.status == 404 {
            return Err(SyncError::new(ErrorCode::RemoteMissing, "远端目录不存在"));
        }
        if !matches!(response.status, 200 | 207) {
            return Err(status_to_error(response.status));
        }
        let entries = parse_multistatus(&response.body)?;
        let etag = response
            .etag()
            .if_empty_then(|| entries.first().map(|entry| entry.etag.clone()).unwrap_or_default());
        self.observe_etag(response.etag());
        Ok(PropfindResult { status: response.status, etag, entries })
    }

    pub fn options(&mut self, relative: &str) -> Result<OptionsResult, SyncError> {
        let url = self.url_for(relative)?;
        let response = self.http.send(
            HttpRequest {
                method: "OPTIONS",
                url,
                headers: vec![],
                body: None,
                limit: ERROR_BODY_LIMIT,
                auth: Some(&self.auth),
                preemptive_auth: self.preemptive || self.auth_learned,
                follow_redirects: true,
                idempotent: true,
            },
            &mut self.budget,
        )?;
        self.auth_learned = true;
        let allow = response
            .headers
            .get("allow")
            .and_then(|value| value.to_str().ok())
            .unwrap_or("")
            .to_owned();
        Ok(OptionsResult { status: response.status, allow })
    }

    /// 用一次 GET 的 ETag 学习服务器能力。404/错误响应不参与判断。
    pub fn observe_etag(&mut self, etag: String) {
        if matches!(self.etag_mode, EtagMode::Verify) {
            return;
        }
        self.etag_mode = if etag.is_empty() {
            EtagMode::None
        } else if etag.starts_with("W/") {
            EtagMode::Weak
        } else {
            EtagMode::Strong
        };
    }

    pub fn request_count(&self) -> usize {
        self.budget.used()
    }
}

fn encode_segment(segment: &str) -> Result<String, SyncError> {
    if segment.is_empty() || segment == "." || segment == ".." {
        return Err(SyncError::invalid_argument("WebDAV 路径无效"));
    }
    if segment.chars().any(|ch| ch.is_control()) {
        return Err(SyncError::invalid_argument("WebDAV 路径含控制字符"));
    }
    let mut out = String::with_capacity(segment.len());
    for byte in segment.as_bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*byte as char)
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    Ok(out)
}

fn status_to_error(status: u16) -> SyncError {
    if status == 507 {
        return SyncError::new(ErrorCode::NoSpace, "远端空间不足");
    }
    http::status_error(status)
}

trait IfEmptyThen {
    fn if_empty_then(self, fallback: impl FnOnce() -> String) -> String;
}

impl IfEmptyThen for String {
    fn if_empty_then(self, fallback: impl FnOnce() -> String) -> String {
        if self.is_empty() {
            fallback()
        } else {
            self
        }
    }
}

/// 解析 207 Multi-Status。quick-xml 默认不解析 DTD/外部实体；这里只按
/// local name 匹配，命名空间前缀（`D:`、`d:`）不影响结果。
pub fn parse_multistatus(xml: &[u8]) -> Result<Vec<DavEntry>, SyncError> {
    let text = std::str::from_utf8(xml).map_err(|_| SyncError::remote_corrupt("PROPFIND 响应不是 UTF-8"))?;
    let mut reader = Reader::from_str(text);
    reader.config_mut().allow_dangling_amp = true;

    let mut entries = Vec::new();
    let mut current: Option<DavEntry> = None;
    let mut buffer = String::new();
    let mut propstat_ok = false;
    let mut propstat_seen = false;

    loop {
        match reader.read_event() {
            Err(_) => return Err(SyncError::remote_corrupt("PROPFIND XML 解析失败")),
            Ok(Event::Eof) => break,
            Ok(Event::Start(event)) => {
                let name = event.local_name();
                let name = name.as_ref().to_ascii_lowercase();
                buffer.clear();
                match name.as_str() {
                    "response" => {
                        current = Some(DavEntry::default());
                        propstat_ok = false;
                        propstat_seen = false;
                    }
                    "collection" => {
                        if let Some(entry) = current.as_mut() {
                            entry.is_dir = true;
                        }
                    }
                    "propstat" => {
                        propstat_ok = false;
                        propstat_seen = true;
                    }
                    "resourcetype" | "prop" => {}
                    _ => {}
                }
            }
            Ok(Event::Empty(event)) => {
                let name = event.local_name();
                let name = name.as_ref().to_ascii_lowercase();
                if name == "collection" {
                    if let Some(entry) = current.as_mut() {
                        entry.is_dir = true;
                    }
                }
            }
            Ok(Event::Text(event)) => {
                let text = event
                    .xml_content(quick_xml::XmlVersion::Explicit1_0)
                    .into_owned();
                buffer.push_str(&text);
            }
            Ok(Event::CData(event)) => {
                buffer.push_str(event.as_ref());
            }
            Ok(Event::End(event)) => {
                let name = event.local_name();
                let name = name.as_ref().to_ascii_lowercase();
                let value = buffer.trim().to_owned();
                match name.as_str() {
                    "href" => {
                        if let Some(entry) = current.as_mut() {
                            // 实体契约：quick-xml 0.42 把文本里的 `&ref;` 拆成
                            // `Event::GeneralRef` 事件，本解析器将其丢弃（见下方
                            // match 臂），所以 href 里的实体引用会逐字符丢失，
                            // 事后 unescape 救不回来（文本事件里根本不会再有实体）。
                            // href 只用于定位自有 blob 布局（固定目录 + 64 位十六
                            // 进制文件名）：blob_entries 会跳过名字不是 sha256
                            // 十六进制的条目，损坏的 href 等价于「被忽略」，不会
                            // 导致误删。若未来要消费可能含实体的 href，必须在
                            // reader 层处理 GeneralRef 事件。
                            entry.href = decode_href(&value);
                        }
                    }
                    "getetag" => {
                        if let Some(entry) = current.as_mut() {
                            // 同 href 的实体契约：etag 含实体时逐字符丢失；etag
                            // 只用于条件写，丢失即视为不匹配，走重试/读回校验，
                            // 不会写坏数据。
                            entry.etag = value;
                        }
                    }
                    "getcontentlength" => {
                        if let Some(entry) = current.as_mut() {
                            entry.size = value.parse().ok();
                        }
                    }
                    "getlastmodified" => {
                        if let Some(entry) = current.as_mut() {
                            entry.modified = if value.is_empty() {
                                None
                            } else {
                                Some(value.clone())
                            };
                        }
                    }
                    "status" => {
                        if status_code(&value).is_some_and(|code| (200..300).contains(&code)) {
                            propstat_ok = true;
                        }
                    }
                    "response" => {
                        if let Some(entry) = current.take() {
                            if !entry.href.is_empty() && (!propstat_seen || propstat_ok) {
                                entries.push(entry);
                            }
                        }
                    }
                    _ => {}
                }
                buffer.clear();
            }
            Ok(Event::Decl(_))
            | Ok(Event::Comment(_))
            | Ok(Event::PI(_))
            | Ok(Event::DocType(_))
            | Ok(Event::GeneralRef(_)) => {}
        }
    }
    if entries.len() > 10_000 {
        return Err(SyncError::remote_corrupt("PROPFIND 条目过多"));
    }
    Ok(entries)
}

fn status_code(value: &str) -> Option<u16> {
    value
        .split_whitespace()
        .find(|part| part.len() == 3 && part.bytes().all(|byte| byte.is_ascii_digit()))
        .and_then(|part| part.parse().ok())
}

fn decode_href(value: &str) -> String {
    let decoded = crate::error::percent_decode(value);
    // 只保留路径部分；绝对 URL 也归一成 path+query。
    if let Ok(url) = Url::parse(&decoded) {
        let mut out = url.path().to_owned();
        if let Some(query) = url.query() {
            out.push('?');
            out.push_str(query);
        }
        return out;
    }
    decoded
}

/// 远端 blob 列表：文件名中的 64 位十六进制哈希 + 修改时间。
pub fn blob_entries(propfind: &PropfindResult) -> BTreeMap<String, Option<String>> {
    let mut out = BTreeMap::new();
    for entry in &propfind.entries {
        let path = entry.href.split('?').next().unwrap_or("");
        let name = path.rsplit('/').next().unwrap_or("");
        let Some(hash) = name.strip_suffix(".dvpkg") else { continue };
        if !super::package::is_sha256_hex(hash) {
            continue;
        }
        out.insert(hash.to_owned(), entry.modified.clone());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::super::crypto::NONCE_LEN;
    use super::super::package::{
        decode_envelope, encode_envelope, header_aad, MAX_MANIFEST_BYTES, MAX_PACKAGE_BYTES,
    };
    use super::*;

    #[test]
    fn base_url_validation() {
        assert!(WebDavClient::normalize_base("https://dav.example.com/dav", false).is_ok());
        assert_eq!(
            WebDavClient::normalize_base("http://dav.example.com/dav", false)
                .unwrap_err()
                .code,
            ErrorCode::UnsafeUrl
        );
        assert!(WebDavClient::normalize_base("http://dav.example.com/dav", true).is_ok());
        assert!(WebDavClient::normalize_base("https://u:p@dav.example.com/dav", true).is_err());
        assert!(WebDavClient::normalize_base("https://dav.example.com/dav?x=1", true).is_err());
        assert!(WebDavClient::normalize_base("ftp://dav.example.com", true).is_err());
    }

    #[test]
    fn paths_are_percent_encoded_per_segment() {
        let base = WebDavClient::normalize_base("https://dav.example.com/dav/DvPlayer", false).unwrap();
        let http = HttpClient::with_timeouts(
            false,
            std::time::Duration::from_secs(1),
            std::time::Duration::from_secs(1),
            super::super::http::RetryPolicy { attempts: 1, base_delay_ms: 1, max_delay_ms: 1 },
        )
        .unwrap();
        let client = WebDavClient::with_client(
            base,
            BasicAuth::new("u", "p"),
            EtagMode::Strong,
            http,
            RequestBudget::new(4),
        );
        let url = client.url_for("sync/v1/blobs/abc.dvpkg").unwrap();
        assert_eq!(url.path(), "/dav/DvPlayer/sync/v1/blobs/abc.dvpkg");
        assert!(client.url_for("sync/../x").is_err());
    }

    #[test]
    fn parses_namespaced_multistatus() {
        let xml = br#"<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>/dav/DvPlayer/sync/v1/manifest.json</D:href>
    <D:propstat>
      <D:prop>
        <D:getetag>"abc"</D:getetag>
        <D:getcontentlength>123</D:getcontentlength>
        <D:getlastmodified>Tue, 09 Dec 2026 10:00:00 GMT</D:getlastmodified>
        <D:resourcetype/>
      </D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
  <D:response>
    <D:href>/dav/DvPlayer/sync/v1/blobs/</D:href>
    <D:propstat>
      <D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
      <D:status>HTTP/1.1 200 OK</D:status>
    </D:propstat>
  </D:response>
</D:multistatus>"#;
        let entries = parse_multistatus(xml).unwrap();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].etag, "\"abc\"");
        assert_eq!(entries[0].size, Some(123));
        assert!(!entries[0].is_dir);
        assert!(entries[1].is_dir);
    }

    #[test]
    fn etag_mode_detection() {
        let base = WebDavClient::normalize_base("https://dav.example.com/dav", false).unwrap();
        let http = HttpClient::with_timeouts(
            false,
            std::time::Duration::from_secs(1),
            std::time::Duration::from_secs(1),
            super::super::http::RetryPolicy { attempts: 1, base_delay_ms: 1, max_delay_ms: 1 },
        )
        .unwrap();
        let mut client = WebDavClient::with_client(
            base,
            BasicAuth::new("u", "p"),
            EtagMode::Strong,
            http,
            RequestBudget::new(4),
        );
        client.observe_etag("W/\"abc\"".into());
        assert_eq!(client.etag_mode, EtagMode::Weak);
        client.observe_etag(String::new());
        assert_eq!(client.etag_mode, EtagMode::None);
        client.etag_mode = EtagMode::Verify;
        client.observe_etag("\"abc\"".into());
        assert_eq!(client.etag_mode, EtagMode::Verify);
    }

    #[test]
    fn envelope_helpers_are_wired() {
        // 这里只验证 webdav 引用的信封 helper 没被误改。
        let nonce = [1u8; NONCE_LEN];
        let bytes = encode_envelope(3, &nonce, b"x-0123456789abcdef");
        let envelope = decode_envelope(&bytes).unwrap();
        assert_eq!(envelope.epoch, 3);
        assert_eq!(header_aad(3)[6], bytes[6]);
        assert!(MAX_MANIFEST_BYTES > 0 && MAX_PACKAGE_BYTES > 0);
    }
}
