//! 夸克网盘（Web 接口，非官方 Open API）的纯 Rust 客户端。
//!
//! 范围（本阶段）：
//! - 扫码登录：二维码内容、状态轮询（未扫 / 已扫 / 确认 / 过期 / 取消 / 失败）、
//!   确认后换完整 Cookie；
//! - 粘贴 Cookie 登录：浏览器头、cURL、JSON 导出、DevTools 表格、Netscape 等；
//! - 登录态校验（`pan.quark.cn/account/info`，只读，不踢设备）；
//! - Cookie 轮换：每个 API 响应检查 `Set-Cookie`，更新完整 Cookie 并提供导出；
//! - 目录列举（单页 100、排序、仅目录/仅文件、全量分页上限、HTML 实体解码）；
//! - 播放直链（`POST /file/download`，直接返回或 `task_id` 异步轮询）。
//!
//! 不做：上传、删除、分享、搜索、转码接口（`/file/v2/play/project` 留接口位）、
//! 本地回环代理、FFI 与源注册。接口与字段依据调研文档
//! `.omp/research/cloud-drive-115-quark.md` §4；响应形态对照 MIT 的
//! rclone Quark 后端（PR #9662）与 QuarkPan（MIT）。
//!
//! 参考实现与许可证：
//! - rclone `backend/quark`（MIT，<https://github.com/rclone/rclone/pull/9662>）：
//!   接口路径、Cookie 轮换、`file/download` 与 `task` 轮询流程的事实来源；
//! - QuarkPan（MIT，<https://github.com/lich0821/QuarkPan>）：扫码状态码与
//!   `account/info` 换 Cookie 流程；
//! - 同项目 115 分支的 `cloud/p115`：错误分类、限速器、响应边界与 mock 服务器
//!   的等价实现——已按 PR #31 评审决议提升到 `cloud/mod.rs` 共享层，本模块
//!   不再自带拷贝。
//!
//! 以上均按接口事实重写，没有逐行复制；如后续转写具体函数，在源文件头保留
//! 原版权与 MIT 声明，并在 PR 正文列出。

mod client;
mod cookie;
mod login;

pub use client::{CloudEntry, DirPage, EntryFilter, PlayLink, QuarkSort};
pub use cookie::{parse_cookie_string, Credential};
pub use login::{check_login_cookie, LoginAccount, QrSession, QrState, QrStatus};

use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use reqwest::blocking::{Client, RequestBuilder, Response};
use reqwest::header::{ACCEPT, COOKIE, LOCATION, ORIGIN, REFERER, USER_AGENT};
use reqwest::Method;
use serde_json::{json, Map, Value};
use zeroize::Zeroizing;

use super::{
    default_limiter, drain_bounded, json_bool, json_i64, json_str, json_u64, network_error,
    read_limited, sanitize_detail, CloudError, CloudErrorKind, CloudResult, RateLimiter,
    RetryPolicy,
};
use login::LoginState;

/// 夸克桌面客户端 UA。浏览器 UA 下载大文件会被拒（错误码 23018）。
///
/// 与 rclone Quark 后端、OpenList 夸克驱动的默认值一致；播放请求必须带同一个 UA。
pub const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch";

pub(crate) const REFERER_QUARK: &str = "https://pan.quark.cn/";
pub(crate) const ORIGIN_QUARK: &str = "https://pan.quark.cn";
/// 单页上限（调研 §4.3）。
pub(crate) const MAX_PAGE_SIZE: u32 = 100;
/// API JSON 响应上限。
pub(crate) const MAX_JSON_BYTES: usize = 8 * 1024 * 1024;
/// 同时保留的扫码会话数上限（调研 §4.2）。
pub(crate) const MAX_LOGIN_SESSIONS: usize = 4;

/// 各接口的基地址。默认是夸克官方域名；单元测试替换成 `127.0.0.1` mock。
#[derive(Clone, Debug)]
pub struct QuarkEndpoints {
    pub uop: String,
    pub pan: String,
    pub drive: String,
}

impl Default for QuarkEndpoints {
    fn default() -> Self {
        Self {
            uop: "https://uop.quark.cn".into(),
            pan: "https://pan.quark.cn".into(),
            drive: "https://drive-pc.quark.cn".into(),
        }
    }
}

/// 客户端配置。默认值即产品默认值，三端不要各自改。
#[derive(Clone, Debug)]
pub struct QuarkOptions {
    pub endpoints: QuarkEndpoints,
    pub user_agent: String,
    /// 与媒体源配置的代理一致；空表示直连。
    pub proxy: String,
    pub timeout: Duration,
    pub connect_timeout: Duration,
    pub max_json_bytes: usize,
    pub retry: RetryPolicy,
    /// `None` 使用进程级共享限速器（2 req/s、突发 4）。
    pub limiter: Option<Arc<RateLimiter>>,
    /// 扫码会话在核心侧保留的时长（调研 §4.2：5 分钟）。
    pub login_session_ttl: Duration,
    /// 异步下载任务的轮询间隔与次数上限。
    pub task_poll_interval: Duration,
    pub task_poll_attempts: u32,
}

impl Default for QuarkOptions {
    fn default() -> Self {
        Self {
            endpoints: QuarkEndpoints::default(),
            user_agent: DEFAULT_USER_AGENT.to_owned(),
            proxy: String::new(),
            timeout: Duration::from_secs(15),
            connect_timeout: Duration::from_secs(8),
            max_json_bytes: MAX_JSON_BYTES,
            retry: RetryPolicy::default(),
            limiter: None,
            login_session_ttl: Duration::from_secs(300),
            task_poll_interval: Duration::from_millis(500),
            task_poll_attempts: 30,
        }
    }
}

pub(crate) struct Http {
    pub(crate) api: Client,
    /// 登录换 Cookie 专用：不自动跟随重定向，手动逐跳收集 `Set-Cookie`。
    pub(crate) raw: Client,
    pub(crate) options: QuarkOptions,
    pub(crate) limiter: Arc<RateLimiter>,
}

pub(crate) struct CredentialState {
    credential: Option<Credential>,
    /// 响应轮换过 Cookie、还没被导出。
    dirty: bool,
}

/// 夸克客户端。凭据可缺省（只做扫码登录时不需要 Cookie）。
pub struct Quark {
    pub(crate) http: Http,
    pub(crate) credential: Mutex<CredentialState>,
    pub(crate) sessions: Mutex<HashMap<String, LoginState>>,
}

impl std::fmt::Debug for Quark {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let (authenticated, dirty) = {
            let state = lock_mutex(&self.credential);
            (state.credential.is_some(), state.dirty)
        };
        let sessions = lock_mutex(&self.sessions).len();
        f.debug_struct("Quark")
            .field("options", &self.http.options)
            .field("authenticated", &authenticated)
            .field("credential_dirty", &dirty)
            .field("login_sessions", &sessions)
            .finish_non_exhaustive()
    }
}

impl Quark {
    /// 未登录客户端：只能调 `qr_start` / `qr_poll` / `qr_exchange` / `qr_cancel`。
    pub fn anonymous(options: QuarkOptions) -> CloudResult<Self> {
        Self::build(None, options)
    }

    /// 已登录客户端：接受扫码换到的 Cookie 或用户粘贴的 Cookie。
    pub fn with_credential(credential: Credential, options: QuarkOptions) -> CloudResult<Self> {
        Self::build(Some(credential), options)
    }

    fn build(credential: Option<Credential>, options: QuarkOptions) -> CloudResult<Self> {
        let api = build_client(&options, same_origin_policy())?;
        let raw = build_client(&options, reqwest::redirect::Policy::none())?;
        let limiter = options.limiter.clone().unwrap_or_else(default_limiter);
        Ok(Self {
            http: Http {
                api,
                raw,
                options,
                limiter,
            },
            credential: Mutex::new(CredentialState {
                credential,
                dirty: false,
            }),
            sessions: Mutex::new(HashMap::new()),
        })
    }

    /// JSON 进 JSON 出的统一入口，语义对应后续 FFI 的 `dv_cloud_*`。
    ///
    /// 操作与 payload（缺省字段用默认值）：
    /// - `qr_start` → [`QrSession`]
    /// - `qr_poll` `{session}` → [`QrState`]
    /// - `qr_exchange` `{session}` → `{cookie,fields,user_id,user_name,member_type,is_vip,avatar_url,saved_at}`
    /// - `qr_cancel` `{session}` → `{canceled:true}`
    /// - `check_login` → [`LoginAccount`]
    /// - `list_dir` `{fid?,page?,size?,sort?,asc?,filter?}` → [`DirPage`]
    /// - `list_all` `{fid?,filter?}` → `{entries,count}`
    /// - `play_url` `{fid}` → [`PlayLink`]
    ///
    /// 成功返回紧凑 JSON；失败返回 [`CloudError`]，界面按 `code()` 处理。
    pub fn call(&self, op: &str, payload: &str) -> CloudResult<String> {
        let payload = parse_payload(payload)?;
        let value = match op {
            "qr_start" => serde_json::to_value(self.start_qr()?).map_err(internal_json)?,
            "qr_poll" => {
                let session = required_str(&payload, "session")?;
                serde_json::to_value(self.poll_qr(session)?).map_err(internal_json)?
            }
            "qr_exchange" => {
                let session = required_str(&payload, "session")?;
                serde_json::to_value(self.exchange_qr(session)?.to_json()).map_err(internal_json)?
            }
            "qr_cancel" => {
                let session = required_str(&payload, "session")?;
                self.cancel_qr(session)?;
                json!({ "canceled": true })
            }
            "check_login" => serde_json::to_value(self.check_login()?).map_err(internal_json)?,
            "list_dir" => {
                let fid = optional_str(&payload, "fid").unwrap_or("0");
                let page = optional_u64(&payload, "page")
                    .unwrap_or(1)
                    .min(u32::MAX as u64) as u32;
                let size = optional_u64(&payload, "size")
                    .unwrap_or(MAX_PAGE_SIZE as u64)
                    .min(MAX_PAGE_SIZE as u64) as u32;
                let sort = match optional_str(&payload, "sort") {
                    Some(value) => QuarkSort::from_str(value)?,
                    None => QuarkSort::default(),
                };
                let asc = payload
                    .get("asc")
                    .and_then(|value| json_bool(Some(value)))
                    .unwrap_or(false);
                let filter = match optional_str(&payload, "filter") {
                    Some(value) => EntryFilter::from_str(value)?,
                    None => EntryFilter::default(),
                };
                let page = self.list_dir(fid, page, size, sort, asc, filter)?;
                serde_json::to_value(page).map_err(internal_json)?
            }
            "list_all" => {
                let fid = optional_str(&payload, "fid").unwrap_or("0");
                let filter = match optional_str(&payload, "filter") {
                    Some(value) => EntryFilter::from_str(value)?,
                    None => EntryFilter::default(),
                };
                let entries = self.list_all(fid, filter)?;
                json!({ "entries": entries, "count": entries.len() })
            }
            "play_url" => {
                let fid = required_str(&payload, "fid")?;
                serde_json::to_value(self.play_url(fid)?).map_err(internal_json)?
            }
            other => {
                return Err(CloudError::invalid_input(&format!("未知操作 {other}")));
            }
        };
        serde_json::to_string(&value).map_err(internal_json)
    }

    // —— 内部请求助手（login / client 子模块共用） ——

    pub(crate) fn api_json(
        &self,
        method: Method,
        url: &str,
        query: &[(&str, String)],
        body: Option<&Value>,
        auth: bool,
    ) -> CloudResult<Value> {
        let cookie = if auth {
            Some(self.cookie_snapshot()?)
        } else {
            None
        };
        let response = self.send(cookie.as_deref().map(String::as_str), || {
            let mut request = self.http.api.request(method.clone(), url);
            if !query.is_empty() {
                request = request.query(query);
            }
            if let Some(body) = body {
                request = request.json(body);
            }
            request
        })?;
        if auth {
            self.merge_response_cookies(&response);
        }
        self.read_json(response, true)
    }

    /// 账号接口不是统一信封，单独走「不检查 status/code」的读取。
    ///
    /// 用不自动跟随重定向的客户端手动逐跳收集 `Set-Cookie`，
    /// 避免 302 上轮换的 Cookie 被 reqwest 吞掉。
    pub(crate) fn api_get_unchecked(
        &self,
        url: &str,
        query: &[(&str, String)],
    ) -> CloudResult<Value> {
        let mut current = if query.is_empty() {
            url.to_owned()
        } else {
            let mut parsed =
                url::Url::parse(url).map_err(|_| CloudError::invalid_input("账号接口地址"))?;
            for (key, value) in query {
                parsed.query_pairs_mut().append_pair(key, value);
            }
            parsed.to_string()
        };
        for _ in 0..=5 {
            let cookie = self.cookie_snapshot()?;
            let response = self.send(Some(cookie.as_str()), || self.http.raw.get(&current))?;
            self.merge_response_cookies(&response);
            if response.status().is_redirection() {
                let location = response
                    .headers()
                    .get(LOCATION)
                    .and_then(|value| value.to_str().ok())
                    .ok_or_else(|| provider_changed("夸克账号接口重定向缺少 Location"))?;
                let base = url::Url::parse(&current)
                    .map_err(|_| provider_changed("夸克账号接口返回了非法 URL"))?;
                let next = base
                    .join(location)
                    .map_err(|_| provider_changed("夸克账号接口返回了非法重定向地址"))?;
                if !redirect_allowed(&self.http.options.endpoints, &next) {
                    return Err(provider_changed("夸克账号接口重定向到了未授权域名"));
                }
                current = next.to_string();
                continue;
            }
            return self.read_json(response, false);
        }
        Err(provider_changed("夸克账号接口重定向次数过多"))
    }

    pub(crate) fn send<F>(&self, cookie: Option<&str>, build: F) -> CloudResult<Response>
    where
        F: Fn() -> RequestBuilder,
    {
        let max_attempts = self.http.options.retry.max_attempts.max(1);
        let mut attempt = 0;
        loop {
            attempt += 1;
            self.http.limiter.acquire();
            let mut request = build()
                .header(USER_AGENT, self.http.options.user_agent.as_str())
                .header(REFERER, REFERER_QUARK)
                .header(ORIGIN, ORIGIN_QUARK)
                .header(ACCEPT, "application/json, text/plain, */*");
            if let Some(cookie) = cookie {
                let mut value = reqwest::header::HeaderValue::from_str(cookie).map_err(|_| {
                    CloudError::new(
                        CloudErrorKind::InvalidInput,
                        "夸克 Cookie 含非法头部字符",
                    )
                })?;
                value.set_sensitive(true);
                request = request.header(COOKIE, value);
            }
            match request.send() {
                Ok(mut response) => {
                    let status = response.status().as_u16();
                    if status == 429 {
                        // 先把响应体有界排空（与 read_limited 同一上限），
                        // 避免连接池把半读的连接留给下一次重试，也避免无界
                        // 读入超大正文。
                        drain_bounded(&mut response, self.http.options.max_json_bytes);
                        self.http.limiter.penalize(Duration::from_secs(30));
                        if attempt < max_attempts {
                            std::thread::sleep(self.http.options.retry.delay(attempt));
                            continue;
                        }
                        return Err(rate_limited(Some(429), ""));
                    }
                    if (500..=599).contains(&status) {
                        drain_bounded(&mut response, self.http.options.max_json_bytes);
                        if attempt < max_attempts {
                            std::thread::sleep(self.http.options.retry.delay(attempt));
                            continue;
                        }
                        return Err(service_unavailable(status));
                    }
                    if status == 401 || status == 403 {
                        return Err(auth_error(None, "").with_status(status));
                    }
                    return Ok(response);
                }
                Err(error) => {
                    let retryable = error.is_timeout() || error.is_connect() || error.is_request();
                    if retryable && attempt < max_attempts {
                        std::thread::sleep(self.http.options.retry.delay(attempt));
                        continue;
                    }
                    return Err(network_error(&error));
                }
            }
        }
    }

    pub(crate) fn read_json(&self, response: Response, checked: bool) -> CloudResult<Value> {
        let status = response.status().as_u16();
        let bytes = read_limited(response, self.http.options.max_json_bytes)?;
        let value = match serde_json::from_slice::<Value>(&bytes) {
            Ok(Value::Object(map)) => Value::Object(map),
            Ok(_) => return Err(provider_changed("夸克接口返回了非对象 JSON")),
            Err(_) => {
                if !(200..=299).contains(&status) {
                    return Err(http_status_error(status));
                }
                return Err(provider_changed(
                    "夸克接口返回了非 JSON 响应（接口可能已变化）",
                ));
            }
        };
        if checked {
            check_api_state(&value, Some(status))?;
            if !(200..=299).contains(&status) {
                return Err(http_status_error(status));
            }
        } else if !(200..=299).contains(&status) {
            return Err(http_status_error(status));
        }
        Ok(value)
    }

    /// 发完请求后合并 `Set-Cookie`。锁只保护 Cookie 字段。
    pub(crate) fn merge_response_cookies(&self, response: &Response) -> bool {
        let mut state = lock_mutex(&self.credential);
        let Some(credential) = state.credential.as_mut() else {
            return false;
        };
        let changed = credential.merge_set_cookie_headers(response.headers());
        if changed {
            state.dirty = true;
        }
        changed
    }

    /// Cookie 明文快照。评审 #13：返回 `Zeroizing` 包装，Drop 时
    /// 清零——调用方只用于构造请求头，不让明文副本驻留。
    pub(crate) fn cookie_snapshot(&self) -> CloudResult<Zeroizing<String>> {
        let state = lock_mutex(&self.credential);
        state
            .credential
            .as_ref()
            .map(|credential| Zeroizing::new(credential.cookie_header()))
            .ok_or_else(CloudError::needs_auth)
    }

    pub(crate) fn credential_user_id(&self) -> Option<String> {
        let state = lock_mutex(&self.credential);
        state
            .credential
            .as_ref()
            .and_then(Credential::user_id)
            .map(str::to_owned)
    }

    /// 导出当前完整 Cookie，供调用方写入安全存储。
    ///
    /// 返回值是账号级凭据，**不要**写日志、不要放进错误信息或调试面板。
    pub fn export_cookie(&self) -> Option<String> {
        let state = lock_mutex(&self.credential);
        state.credential.as_ref().map(Credential::cookie_header)
    }

    /// 只有当响应轮换过 Cookie 时才返回最新值，并清掉 dirty。
    ///
    /// 供未来 `dv_hub_credentials` 在每次调用后取走；返回值不得进日志。
    pub fn take_updated_cookie(&self) -> Option<String> {
        let mut state = lock_mutex(&self.credential);
        if !state.dirty {
            return None;
        }
        state.dirty = false;
        state.credential.as_ref().map(Credential::cookie_header)
    }

    // —— 扫码会话注册表（最多 4 个、5 分钟） ——

    pub(crate) fn register_session(&self, state: LoginState) -> CloudResult<String> {
        let id = random_hex(16)?;
        let ttl = self.http.options.login_session_ttl;
        let mut sessions = lock_mutex(&self.sessions);
        sessions.retain(|_, session| session.created.elapsed() <= ttl);
        if sessions.len() >= MAX_LOGIN_SESSIONS {
            if let Some(oldest) = sessions
                .iter()
                .min_by_key(|(_, session)| session.created)
                .map(|(id, _)| id.clone())
            {
                sessions.remove(&oldest);
            }
        }
        sessions.insert(id.clone(), state);
        Ok(id)
    }

    pub(crate) fn take_session_state(&self, session: &str) -> CloudResult<LoginState> {
        let id = session.trim();
        if id.is_empty() {
            return Err(CloudError::invalid_input("session"));
        }
        let mut sessions = lock_mutex(&self.sessions);
        sessions.remove(id).ok_or_else(|| {
            CloudError::invalid_input("session（登录会话不存在或已过期，请重新获取二维码）")
        })
    }

    pub(crate) fn restore_session_state(&self, session: &str, state: LoginState) {
        let ttl = self.http.options.login_session_ttl;
        if state.created.elapsed() > ttl {
            return;
        }
        let mut sessions = lock_mutex(&self.sessions);
        if sessions.len() >= MAX_LOGIN_SESSIONS && !sessions.contains_key(session) {
            if let Some(oldest) = sessions
                .iter()
                .min_by_key(|(_, session)| session.created)
                .map(|(id, _)| id.clone())
            {
                sessions.remove(&oldest);
            }
        }
        sessions.insert(session.to_owned(), state);
    }

    pub(crate) fn remove_session_state(&self, session: &str) {
        let mut sessions = lock_mutex(&self.sessions);
        sessions.remove(session);
    }

    #[cfg(test)]
    fn session_count(&self) -> usize {
        lock_mutex(&self.sessions).len()
    }
}

fn build_client(options: &QuarkOptions, policy: reqwest::redirect::Policy) -> CloudResult<Client> {
    let mut builder = Client::builder()
        .timeout(options.timeout)
        .connect_timeout(options.connect_timeout)
        .redirect(policy);
    let proxy = options.proxy.trim();
    if !proxy.is_empty() {
        let configured = reqwest::Proxy::all(proxy)
            .map_err(|_| CloudError::invalid_input("代理地址"))?;
        builder = builder.proxy(configured);
    }
    builder.build().map_err(|_| {
        CloudError::new(
            CloudErrorKind::Internal,
            "无法初始化夸克 HTTP 客户端（TLS 初始化失败）",
        )
    })
}

/// 手动跟随重定向时允许的目标：配置的接口 host（测试用 http mock）或
/// 夸克官方 `https://*.quark.cn`。跨 host / 跨 scheme 一律拒绝。
pub(crate) fn redirect_allowed(endpoints: &QuarkEndpoints, url: &url::Url) -> bool {
    let Some(host) = url.host_str().map(str::to_ascii_lowercase) else {
        return false;
    };
    let configured = [&endpoints.uop, &endpoints.pan, &endpoints.drive]
        .iter()
        .filter_map(|endpoint| url::Url::parse(endpoint).ok())
        .any(|endpoint| {
            endpoint.host_str().map(str::to_ascii_lowercase) == Some(host.clone())
                && endpoint.scheme() == url.scheme()
        });
    if configured {
        return true;
    }
    url.scheme() == "https" && (host == "quark.cn" || host.ends_with(".quark.cn"))
}

/// 登录/业务 API 只跟随同源重定向，避免把 Cookie 带去其它 host。
fn same_origin_policy() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        let same_origin = attempt.previous().first().is_some_and(|initial| {
            initial.scheme() == attempt.url().scheme()
                && initial.host_str() == attempt.url().host_str()
                && initial.port_or_known_default() == attempt.url().port_or_known_default()
        });
        if !same_origin {
            return attempt.error("已阻止跨源重定向");
        }
        reqwest::redirect::Policy::limited(10).redirect(attempt)
    })
}

fn parse_payload(payload: &str) -> CloudResult<Map<String, Value>> {
    let text = payload.trim();
    if text.is_empty() {
        return Ok(Map::new());
    }
    match serde_json::from_str::<Value>(text) {
        Ok(Value::Object(map)) => Ok(map),
        Ok(_) => Err(CloudError::invalid_input("payload 必须是 JSON 对象")),
        Err(_) => Err(CloudError::invalid_input("payload 不是合法 JSON")),
    }
}

fn required_str<'a>(payload: &'a Map<String, Value>, field: &str) -> CloudResult<&'a str> {
    optional_str(payload, field)
        .filter(|value| !value.trim().is_empty())
        .ok_or_else(|| CloudError::invalid_input(field))
}

fn optional_str<'a>(payload: &'a Map<String, Value>, field: &str) -> Option<&'a str> {
    payload
        .get(field)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|value| !value.is_empty())
}

fn optional_u64(payload: &Map<String, Value>, field: &str) -> Option<u64> {
    payload
        .get(field)
        .and_then(|value| json_u64(Some(value)))
}

fn internal_json(_error: serde_json::Error) -> CloudError {
    CloudError::new(CloudErrorKind::Internal, "无法序列化结果")
}

pub(crate) fn lock_mutex<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    match mutex.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    }
}

pub(crate) fn random_hex(bytes: usize) -> CloudResult<String> {
    use std::fmt::Write as _;
    let mut buffer = vec![0u8; bytes];
    getrandom::fill(&mut buffer).map_err(|_| {
        CloudError::new(CloudErrorKind::Internal, "无法生成随机登录会话 id")
    })?;
    let mut out = String::with_capacity(bytes.saturating_mul(2));
    for byte in buffer {
        let _ = write!(out, "{byte:02x}");
    }
    Ok(out)
}

// —— 错误分类 ——

const AUTH_CODE: i64 = 31_001;
const INVALID_ARGUMENT_CODE: i64 = 14_001;
const NOT_FOUND_CODE: i64 = 21_001;
const CONFLICT_CODE: i64 = 32_003;

pub(crate) fn check_api_state(value: &Value, http_status: Option<u16>) -> CloudResult<()> {
    let map = value
        .as_object()
        .ok_or_else(|| provider_changed("夸克响应不是对象"))?;
    let status = json_i64(map.get("status"));
    let code = json_i64(map.get("code"));
    let message = json_str(map.get("message"))
        .or_else(|| json_str(map.get("msg")))
        .unwrap_or("");
    let http_ok = http_status
        .map(|status| (200..=299).contains(&status))
        .unwrap_or(true);
    let success = match code {
        Some(0) => matches!(status, None | Some(0) | Some(200)),
        None => status == Some(200),
        _ => false,
    };
    if success && http_ok {
        return Ok(());
    }

    if let Some(code) = code {
        if code == AUTH_CODE {
            return Err(auth_error(Some(code), message));
        }
        if code == INVALID_ARGUMENT_CODE {
            return Err(CloudError::new(
                CloudErrorKind::InvalidInput,
                format!("夸克拒绝了参数{}", detail_suffix(message)),
            )
            .with_api_code(code));
        }
        if code == NOT_FOUND_CODE {
            return Err(not_found(code, message));
        }
        if code == CONFLICT_CODE
            && (http_status == Some(429) || looks_like_rate(message))
        {
            return Err(rate_limited(Some(code), message));
        }
    }
    if looks_like_risk(message) {
        return Err(risk_error(message));
    }
    if http_status == Some(429) || looks_like_rate(message) {
        return Err(rate_limited(code, message));
    }
    if let Some(status_http) = http_status {
        if status_http >= 500 {
            return Err(service_unavailable(status_http));
        }
        if (400..=499).contains(&status_http) && code.is_none() {
            return Err(http_status_error(status_http));
        }
    }

    let detail = sanitize_detail(message, 120);
    let status_text = status.map(|value| value.to_string()).unwrap_or_else(|| "-".to_owned());
    let code_text = code.map(|value| value.to_string()).unwrap_or_else(|| "-".to_owned());
    let text = if detail.is_empty() {
        format!("夸克接口返回失败（status={status_text} code={code_text}）")
    } else {
        format!("夸克接口返回失败：{detail}")
    };
    let mut error = CloudError::new(CloudErrorKind::ProviderChanged, text);
    if let Some(code) = code {
        error = error.with_api_code(code);
    }
    if let Some(status) = http_status {
        error = error.with_status(status);
    }
    Err(error)
}

fn detail_suffix(message: &str) -> String {
    let detail = sanitize_detail(message, 80);
    if detail.is_empty() {
        String::new()
    } else {
        format!("：{detail}")
    }
}

pub(crate) fn auth_error(code: Option<i64>, detail: &str) -> CloudError {
    let mut error = CloudError::new(
        CloudErrorKind::AuthExpired,
        format!("夸克登录已失效，请重新扫码{}", detail_suffix(detail)),
    );
    if let Some(code) = code {
        error = error.with_api_code(code);
    }
    error
}

pub(crate) fn rate_limited(code: Option<i64>, detail: &str) -> CloudError {
    let mut error = CloudError::new(
        CloudErrorKind::RateLimited,
        format!("夸克请求过于频繁，请稍后重试{}", detail_suffix(detail)),
    )
    .retryable();
    if let Some(code) = code {
        error = error.with_api_code(code);
    }
    error
}

pub(crate) fn risk_error(detail: &str) -> CloudError {
    CloudError::new(
        CloudErrorKind::RiskControl,
        format!(
            "夸克触发了风控校验，请稍后在官方客户端重试{}",
            detail_suffix(detail)
        ),
    )
}

pub(crate) fn not_found(code: i64, detail: &str) -> CloudError {
    CloudError::new(
        CloudErrorKind::NotFound,
        format!("夸克文件不存在或已删除{}", detail_suffix(detail)),
    )
    .with_api_code(code)
}

pub(crate) fn provider_changed(message: &str) -> CloudError {
    CloudError::new(CloudErrorKind::ProviderChanged, message)
}

fn service_unavailable(status: u16) -> CloudError {
    CloudError::new(CloudErrorKind::Network, "夸克服务暂时不可用")
        .retryable()
        .with_status(status)
}

fn http_status_error(status: u16) -> CloudError {
    let error = match status {
        300..=399 => provider_changed("夸克接口重定向到了未授权地址"),
        404 | 405 => provider_changed("夸克接口不存在（接口路径可能已变化）"),
        408 => CloudError::new(CloudErrorKind::Timeout, "夸克请求超时"),
        429 => rate_limited(None, ""),
        400..=499 => provider_changed("夸克拒绝了请求（HTTP 4xx）"),
        _ => service_unavailable(status),
    };
    error.with_status(status)
}

fn looks_like_rate(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    [
        "too many",
        "rate limit",
        "频繁",
        "限流",
        "稍后再试",
    ]
    .iter()
    .any(|needle| lower.contains(needle))
}

pub(crate) fn looks_like_risk(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    [
        "风控",
        "人机",
        "验证码",
        "risk",
        "captcha",
        "security check",
    ]
    .iter()
    .any(|needle| lower.contains(needle))
}

/// 播放 URL 的 host 必须在夸克已知域名内，拒绝内网与任意 host。
///
/// 依据：rclone Quark 后端的 `isQuarkHost` 只接受 `quark.cn` / `*.quark.cn`；
/// 调研 §4.4 也只确认了 `*.quark.cn` 一族。直链签名绑定签发时的 Cookie，
/// 因此这里只做校验，不补任何查询参数。
pub(crate) fn trusted_quark_url(raw: &str) -> CloudResult<url::Url> {
    let parsed = url::Url::parse(raw)
        .map_err(|_| provider_changed("夸克返回的播放地址不是合法 URL"))?;
    if parsed.scheme() != "https" {
        return Err(provider_changed("夸克返回的播放地址不是 https"));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(provider_changed("夸克返回的播放地址包含账号信息"));
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| provider_changed("夸克返回的播放地址缺少 host"))?
        .to_ascii_lowercase();
    let allowed = host == "quark.cn" || host.ends_with(".quark.cn");
    if !allowed {
        return Err(provider_changed("夸克返回的播放地址域名不在允许列表"));
    }
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn state_errors_are_classified() {
        let auth = check_api_state(&json!({"status": 401, "code": 31001, "message": "未登录"}), Some(401))
            .unwrap_err();
        assert_eq!(auth.code(), "AUTH_EXPIRED");
        let not_found =
            check_api_state(&json!({"status": 404, "code": 21001}), Some(404)).unwrap_err();
        assert_eq!(not_found.code(), "NOT_FOUND");
        let invalid =
            check_api_state(&json!({"status": 400, "code": 14001}), Some(400)).unwrap_err();
        assert_eq!(invalid.code(), "INVALID_ARGUMENT");
        let rate = check_api_state(
            &json!({"status": 429, "code": 32003, "message": "too many requests"}),
            Some(429),
        )
        .unwrap_err();
        assert_eq!(rate.code(), "RATE_LIMITED");
        assert!(rate.is_retryable());
        let risk = check_api_state(&json!({"status": 200, "code": 32003, "message": "触发风控"}), Some(200))
            .unwrap_err();
        assert_eq!(risk.code(), "RISK_CONTROL");
        let changed = check_api_state(&json!({"status": 200, "code": 99999}), Some(200)).unwrap_err();
        assert_eq!(changed.code(), "PROVIDER_CHANGED");
        assert!(check_api_state(&json!({"status": 200, "code": 0, "data": []}), Some(200)).is_ok());
        assert!(check_api_state(&json!({"status": 200, "data": []}), Some(200)).is_ok());
    }

    #[test]
    fn trusted_hosts_only() {
        assert!(trusted_quark_url("https://cdn.quark.cn/a").is_ok());
        assert!(trusted_quark_url("https://pds.quark.cn/a").is_ok());
        assert!(trusted_quark_url("https://quark.cn/a").is_ok());
        assert!(trusted_quark_url("http://cdn.quark.cn/a").is_err());
        assert!(trusted_quark_url("https://127.0.0.1/a").is_err());
        assert!(trusted_quark_url("https://quark.cn.evil.test/a").is_err());
        assert!(trusted_quark_url("https://evilquark.cn/a").is_err());
        assert!(trusted_quark_url("https://user:pass@cdn.quark.cn/a").is_err());
    }

    #[test]
    fn options_default_to_documented_values() {
        let options = QuarkOptions::default();
        assert_eq!(options.user_agent, DEFAULT_USER_AGENT);
        assert_eq!(options.timeout, Duration::from_secs(15));
        assert_eq!(options.connect_timeout, Duration::from_secs(8));
        assert_eq!(options.max_json_bytes, MAX_JSON_BYTES);
        assert_eq!(options.retry.max_attempts, 3);
        assert_eq!(options.login_session_ttl, Duration::from_secs(300));
        assert_eq!(options.task_poll_attempts, 30);
        assert_eq!(options.endpoints.drive, "https://drive-pc.quark.cn");
    }

    #[test]
    fn payload_validation_does_not_touch_network() {
        let client = Quark::anonymous(QuarkOptions::default()).unwrap();
        assert_eq!(
            client.call("qr_poll", "{}").unwrap_err().kind(),
            CloudErrorKind::InvalidInput
        );
        assert_eq!(
            client.call("unknown", "{}").unwrap_err().code(),
            "INVALID_ARGUMENT"
        );
        assert_eq!(
            client.call("play_url", "{}").unwrap_err().kind(),
            CloudErrorKind::InvalidInput
        );
        assert_eq!(
            client.call("qr_start", "[]").unwrap_err().kind(),
            CloudErrorKind::InvalidInput
        );
    }

    #[test]
    fn debug_never_prints_credentials() {
        let credential = Credential::parse("__puus=SUPER-SECRET; __pus=ALSO-SECRET").unwrap();
        let client = Quark::with_credential(credential, QuarkOptions::default()).unwrap();
        let text = format!("{client:?}");
        assert!(!text.contains("SUPER-SECRET"));
        assert!(!text.contains("ALSO-SECRET"));
        assert!(text.contains("authenticated: true"));
        assert_eq!(client.session_count(), 0);
    }

    #[test]
    fn export_and_dirty_tracking() {
        let credential = Credential::parse("__puus=one").unwrap();
        let client = Quark::with_credential(credential, QuarkOptions::default()).unwrap();
        assert_eq!(client.take_updated_cookie(), None);
        assert!(client.export_cookie().unwrap().contains("__puus=one"));
    }
}
