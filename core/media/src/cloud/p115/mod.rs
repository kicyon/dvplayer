//! 115 网盘（Web / App 接口，非官方 Open API）的纯 Rust 客户端。
//!
//! 范围（本阶段）：
//! - 扫码登录：可选登录端、二维码内容、状态轮询、确认后换 Cookie；
//! - 粘贴 Cookie 登录：多格式解析，凭据零化 + 脱敏 Debug；
//! - 登录态校验（不踢其它设备）；
//! - 目录列举（单页 / 全量分页）、文件信息；
//! - 播放直链（`m115` 加密封包、302 `dl302` 二跳、取链 UA 绑定）。
//!
//! 不做：上传、删除、分享、离线下载、转码接口、本地回环代理、FFI 与源注册。
//! 接口与字段依据调研文档 `.omp/research/cloud-drive-115-quark.md` §3，
//! 加密封包转写自 MIT 的 SheltonZhu/115driver（见 `m115` 文件头）。

mod client;
mod login;
mod m115;

#[cfg(test)]
mod phase0;

pub use client::{
    EntryFilter, P115Sort, CloudEntry, DirPage, PlayLink,
};
pub use login::{
    check_login_cookie, parse_cookie_string, Credential, LoginAccount, QrSession, QrState,
    QrStatus,
};

use std::io::Read;
use std::sync::Arc;
use std::time::Duration;

use reqwest::blocking::{Client, RequestBuilder, Response};
use reqwest::header::{COOKIE, REFERER, USER_AGENT};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};

use super::{
    default_limiter, json_bool, json_i64, json_str, json_u64, read_limited, sanitize_detail,
    CloudError, CloudErrorKind, CloudResult, RateLimiter, RetryPolicy,
};

/// 115 Web API（登录、列目录、校验）的默认 UA。
///
/// 与 115driver 的 `UA115Browser` 一致（MIT）。**不用于取播放直链**：
/// 浏览器类 UA 会让 `downurl` 发 `f=3` 链接，播放时还必须带中转 Cookie；
/// 取链专用 UA 见 [`P115Options::play_user_agent`]，默认空。
pub const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 115Browser/27.0.5.7";

pub(crate) const REFERER_115: &str = "https://115.com/";
/// 单页上限（115driver 的 `MaxDirPageLimit`）。
pub(crate) const MAX_PAGE_LIMIT: u32 = 1150;
/// API JSON 响应上限。
pub(crate) const MAX_JSON_BYTES: usize = 8 * 1024 * 1024;

/// 可选的 115 登录端。
///
/// 115 同一登录端只允许一个活跃会话：扫码会把同 `app` 的旧设备踢下线。
/// 默认选 `alipaymini`：用户自己的 HashSkiff 在同一套 webapi 上用它做过
/// 列表/秒传，是当前唯一有实际使用证据的登录端，且不会踢浏览器。
/// `tv` 更贴近播放器语义，但能否调用 webapi/downurl 尚未实测，作为高级项保留。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum LoginApp {
    AlipayMini,
    WechatMini,
    Tv,
    Android,
    Ios,
    QAndroid,
    Web,
}

impl LoginApp {
    pub const ALL: [LoginApp; 7] = [
        Self::AlipayMini,
        Self::WechatMini,
        Self::Tv,
        Self::Android,
        Self::Ios,
        Self::QAndroid,
        Self::Web,
    ];

    pub fn as_str(self) -> &'static str {
        match self {
            Self::AlipayMini => "alipaymini",
            Self::WechatMini => "wechatmini",
            Self::Tv => "tv",
            Self::Android => "android",
            Self::Ios => "ios",
            Self::QAndroid => "qandroid",
            Self::Web => "web",
        }
    }

    /// 界面展示用的中文标签。
    pub fn label(self) -> &'static str {
        match self {
            Self::AlipayMini => "支付宝小程序（推荐）",
            Self::WechatMini => "微信小程序",
            Self::Tv => "115 电视端",
            Self::Android => "Android App",
            Self::Ios => "iOS App",
            Self::QAndroid => "115 Android 客户端",
            Self::Web => "网页端（会与浏览器 115 登录互踢）",
        }
    }

    pub fn from_str(value: &str) -> CloudResult<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "" => Ok(Self::default()),
            "alipaymini" => Ok(Self::AlipayMini),
            "wechatmini" => Ok(Self::WechatMini),
            "tv" => Ok(Self::Tv),
            "android" => Ok(Self::Android),
            "ios" => Ok(Self::Ios),
            "qandroid" => Ok(Self::QAndroid),
            "web" => Ok(Self::Web),
            other => Err(CloudError::invalid_input(&format!("登录端 {other}"))),
        }
    }
}

impl Default for LoginApp {
    fn default() -> Self {
        Self::AlipayMini
    }
}

impl std::fmt::Display for LoginApp {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.as_str())
    }
}

/// 各接口的基地址。默认是 115 官方域名；单元测试替换成 `127.0.0.1` mock。
#[derive(Clone, Debug)]
pub struct P115Endpoints {
    pub qrcode: String,
    pub passport: String,
    pub webapi: String,
    pub my: String,
    pub proapi: String,
}

impl Default for P115Endpoints {
    fn default() -> Self {
        Self {
            qrcode: "https://qrcodeapi.115.com".into(),
            passport: "https://passportapi.115.com".into(),
            webapi: "https://webapi.115.com".into(),
            my: "https://my.115.com".into(),
            proapi: "https://proapi.115.com".into(),
        }
    }
}

/// 客户端配置。默认值即产品默认值，三端不要各自改。
#[derive(Clone, Debug)]
pub struct P115Options {
    pub endpoints: P115Endpoints,
    /// 登录、列目录、登录态校验用的 UA。
    pub user_agent: String,
    /// 取播放直链（`downurl` 与 `dl302` 中转两跳）用的 UA，默认空字符串。
    ///
    /// 115 按取链 UA 决定直链类型：空 UA 发 `f=1`，播放时保持无 UA 即可；
    /// 浏览器类 UA 发 `f=3`，播放时必须同时带中转下发的 Cookie。
    /// 这里配了非空值时，两跳与返回的播放头都会用它，且必须与播放 UA 一致。
    pub play_user_agent: String,
    /// 与媒体源配置的代理一致；空表示直连。
    pub proxy: String,
    pub timeout: Duration,
    pub connect_timeout: Duration,
    pub max_json_bytes: usize,
    pub retry: RetryPolicy,
    /// `None` 使用进程级共享限速器（2 req/s、突发 4）。
    pub limiter: Option<Arc<RateLimiter>>,
}

impl Default for P115Options {
    fn default() -> Self {
        Self {
            endpoints: P115Endpoints::default(),
            user_agent: DEFAULT_USER_AGENT.to_owned(),
            play_user_agent: String::new(),
            proxy: String::new(),
            timeout: Duration::from_secs(15),
            connect_timeout: Duration::from_secs(8),
            max_json_bytes: MAX_JSON_BYTES,
            retry: RetryPolicy::default(),
            limiter: None,
        }
    }
}

pub(crate) struct Http {
    pub(crate) api: Client,
    /// `downurl` 专用：不自动跟随重定向，先把 302 的 `Set-Cookie` 收下来。
    pub(crate) raw: Client,
    pub(crate) options: P115Options,
    pub(crate) limiter: Arc<RateLimiter>,
}

/// 115 客户端。凭据可缺省（只做扫码登录时不需要 Cookie）。
pub struct P115 {
    pub(crate) http: Http,
    pub(crate) credential: Option<Credential>,
}

impl std::fmt::Debug for P115 {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("P115")
            .field("options", &self.http.options)
            .field("credential", &self.credential)
            .finish_non_exhaustive()
    }
}

impl P115 {
    /// 未登录客户端：只能调 `qr_start` / `qr_poll` / `qr_exchange` / `login_apps`。
    pub fn anonymous(options: P115Options) -> CloudResult<Self> {
        Self::build(None, options)
    }

    /// 已登录客户端：接受扫码换到的 Cookie 或用户粘贴的 Cookie。
    pub fn with_credential(credential: Credential, options: P115Options) -> CloudResult<Self> {
        Self::build(Some(credential), options)
    }

    fn build(credential: Option<Credential>, options: P115Options) -> CloudResult<Self> {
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
            credential,
        })
    }

    /// JSON 进 JSON 出的统一入口，语义对应后续 FFI 的 `dv_cloud_*`。
    ///
    /// 操作与 payload（缺省字段用默认值）：
    /// - `login_apps` → `{apps:[{value,label,default}],default}`
    /// - `qr_start` `{app?}` → [`QrSession`]
    /// - `qr_poll` `{uid,time,sign}` → [`QrState`]
    /// - `qr_exchange` `{uid,app?}` → `{cookie,fields,user_id,user_name,is_vip,app,app_label}`
    /// - `check_login` → [`LoginAccount`]
    /// - `list_dir` `{cid?,offset?,limit?,order?,asc?,filter?}` → [`DirPage`]
    /// - `list_all` `{cid?,filter?}` → `{entries,count}`
    /// - `file_info` `{fileId?|pickCode?}` → [`CloudEntry`]
    /// - `play_url` `{pickcode}` → [`PlayLink`]
    ///
    /// 成功返回紧凑 JSON；失败返回 [`CloudError`]，界面按 `code()` 处理。
    pub fn call(&self, op: &str, payload: &str) -> CloudResult<String> {
        let payload = parse_payload(payload)?;
        let value = match op {
            "login_apps" => json!({
                "apps": LoginApp::ALL.iter().map(|app| json!({
                    "value": app.as_str(),
                    "label": app.label(),
                    "default": *app == LoginApp::default(),
                })).collect::<Vec<_>>(),
                "default": LoginApp::default().as_str(),
            }),
            "qr_start" => {
                let app = match json_str(payload.get("app")) {
                    Some(value) => LoginApp::from_str(value)?,
                    None => LoginApp::default(),
                };
                serde_json::to_value(self.start_qr(app)?).map_err(internal_json)?
            }
            "qr_poll" => {
                let uid = required_str(&payload, "uid")?;
                let sign = required_str(&payload, "sign")?;
                let time = payload
                    .get("time")
                    .and_then(|value| json_i64(Some(value)))
                    .ok_or_else(|| CloudError::invalid_input("time"))?;
                let state = self.poll_qr(uid, time, sign)?;
                serde_json::to_value(state).map_err(internal_json)?
            }
            "qr_exchange" => {
                let uid = required_str(&payload, "uid")?;
                let app = match json_str(payload.get("app")) {
                    Some(value) => LoginApp::from_str(value)?,
                    None => LoginApp::default(),
                };
                let account = self.exchange_qr(uid, app)?;
                serde_json::to_value(account.to_json()).map_err(internal_json)?
            }
            "check_login" => serde_json::to_value(self.check_login()?).map_err(internal_json)?,
            "list_dir" => {
                let cid = optional_str(&payload, "cid").unwrap_or("0");
                let offset = optional_u64(&payload, "offset").unwrap_or(0);
                let limit = optional_u64(&payload, "limit")
                    .unwrap_or(500)
                    .min(MAX_PAGE_LIMIT as u64) as u32;
                let order = match optional_str(&payload, "order") {
                    Some(value) => P115Sort::from_str(value)?,
                    None => P115Sort::default(),
                };
                let asc = payload
                    .get("asc")
                    .and_then(|value| json_bool(Some(value)))
                    .unwrap_or(false);
                let filter = match optional_str(&payload, "filter") {
                    Some(value) => EntryFilter::from_str(value)?,
                    None => EntryFilter::default(),
                };
                let page = self.list_dir(cid, offset, limit, order, asc, filter)?;
                serde_json::to_value(page).map_err(internal_json)?
            }
            "list_all" => {
                let cid = optional_str(&payload, "cid").unwrap_or("0");
                let filter = match optional_str(&payload, "filter") {
                    Some(value) => EntryFilter::from_str(value)?,
                    None => EntryFilter::default(),
                };
                let entries = self.list_all(cid, filter)?;
                json!({ "entries": entries, "count": entries.len() })
            }
            "file_info" => {
                let file_id = optional_str(&payload, "fileId");
                let pick_code = optional_str(&payload, "pickCode");
                let entry = self.file_info(file_id, pick_code)?;
                serde_json::to_value(entry).map_err(internal_json)?
            }
            "play_url" => {
                let pickcode = required_str(&payload, "pickcode")?;
                let link = self.play_url(pickcode)?;
                serde_json::to_value(link).map_err(internal_json)?
            }
            other => {
                return Err(CloudError::invalid_input(&format!("未知操作 {other}")));
            }
        };
        serde_json::to_string(&value).map_err(internal_json)
    }

    // —— 内部请求助手（login / client 子模块共用） ——

    pub(crate) fn get_json(
        &self,
        url: &str,
        query: &[(&str, String)],
        auth: bool,
        checked: bool,
    ) -> CloudResult<Value> {
        let response = self.execute(auth, || {
            let mut request = self.http.api.get(url);
            if !query.is_empty() {
                request = request.query(query);
            }
            request
        })?;
        let value = self.read_json(response)?;
        if checked {
            check_api_state(&value)?;
        }
        Ok(value)
    }

    pub(crate) fn post_form_json(
        &self,
        url: &str,
        form: &[(&str, String)],
        auth: bool,
        checked: bool,
    ) -> CloudResult<Value> {
        let response = self.execute(auth, || {
            self.http
                .api
                .post(url)
                .form(form)
                .header(reqwest::header::CONTENT_TYPE, "application/x-www-form-urlencoded")
        })?;
        let value = self.read_json(response)?;
        if checked {
            check_api_state(&value)?;
        }
        Ok(value)
    }

    pub(crate) fn execute<F>(&self, auth: bool, build: F) -> CloudResult<Response>
    where
        F: Fn() -> RequestBuilder,
    {
        self.execute_with_agent(auth, self.http.options.user_agent.as_str(), build)
    }

    /// 同 [`Self::execute`]，但可指定本次请求的 UA。
    ///
    /// `user_agent` 为空表示**不发** `User-Agent` 头：115 取链要空 UA 才会
    /// 发 `f=1` 直链（见 [`P115Options::play_user_agent`]）。
    pub(crate) fn execute_with_agent<F>(
        &self,
        auth: bool,
        user_agent: &str,
        build: F,
    ) -> CloudResult<Response>
    where
        F: Fn() -> RequestBuilder,
    {
        let cookie = if auth {
            Some(
                self.credential
                    .as_ref()
                    .ok_or_else(CloudError::needs_auth)?
                    .header_value()?,
            )
        } else {
            None
        };
        let max_attempts = self.http.options.retry.max_attempts.max(1);
        let mut attempt = 0;
        loop {
            attempt += 1;
            self.http.limiter.acquire();
            let mut request = build().header(REFERER, REFERER_115);
            if !user_agent.is_empty() {
                request = request.header(USER_AGENT, user_agent);
            }
            if let Some(cookie) = &cookie {
                request = request.header(COOKIE, cookie.clone());
            }
            match request.send() {
                Ok(mut response) => {
                    let status = response.status().as_u16();
                    if status == 429 {
                        // 先把响应体排空（有界），避免连接池把半读的连接留给下一次重试。
                        drain_bounded(&mut response, self.http.options.max_json_bytes);
                        self.http.limiter.penalize(Duration::from_secs(30));
                        if attempt < max_attempts {
                            std::thread::sleep(self.http.options.retry.delay(attempt));
                            continue;
                        }
                        return Err(rate_limited(Some(i64::from(status)), ""));
                    }
                    if (500..=599).contains(&status) {
                        drain_bounded(&mut response, self.http.options.max_json_bytes);
                        if attempt < max_attempts {
                            std::thread::sleep(self.http.options.retry.delay(attempt));
                            continue;
                        }
                        return Err(CloudError::new(CloudErrorKind::Network, "115 服务暂时不可用")
                            .retryable()
                            .with_status(status));
                    }
                    if status == 401 || status == 403 {
                        return Err(CloudError::new(
                            CloudErrorKind::AuthExpired,
                            "115 登录已失效，请重新扫码",
                        )
                        .with_status(status));
                    }
                    return Ok(response);
                }
                Err(error) => {
                    let retryable = error.is_timeout() || error.is_connect() || error.is_request();
                    if retryable && attempt < max_attempts {
                        std::thread::sleep(self.http.options.retry.delay(attempt));
                        continue;
                    }
                    return Err(if error.is_timeout() {
                        CloudError::new(CloudErrorKind::Timeout, "115 请求超时")
                    } else {
                        super::network_error(&error)
                    });
                }
            }
        }
    }

    pub(crate) fn read_json(&self, response: Response) -> CloudResult<Value> {
        let status = response.status();
        let bytes = read_limited(response, self.http.options.max_json_bytes)?;
        if !status.is_success() {
            return Err(http_status_error(status.as_u16()));
        }
        match serde_json::from_slice::<Value>(&bytes) {
            Ok(Value::Object(map)) => Ok(Value::Object(map)),
            Ok(_) => Err(provider_changed("115 接口返回了非对象 JSON")),
            Err(_) => Err(provider_changed("115 接口返回了非 JSON 响应（接口可能已变化）")),
        }
    }
}

/// 有界排空 429/5xx 的响应体。
///
/// 无界的 `response.bytes()` 与模块「响应大小上限」的约定不一致：这里最多读
/// `limit` 字节——正文在上限内会读完（连接可干净地还给连接池），超过上限就
/// 立即停手并让连接废弃。上限复用 [`P115Options::max_json_bytes`]（默认 8MB）：
/// 115 的错误正文通常只有几百字节，8MB 永远不会截断真实错误页，同时把最坏
/// 情况的内存占用压在上限内。
fn drain_bounded(response: &mut Response, limit: usize) {
    let mut sink = std::io::sink();
    let _ = std::io::copy(&mut response.take(limit as u64 + 1), &mut sink);
}

fn build_client(options: &P115Options, policy: reqwest::redirect::Policy) -> CloudResult<Client> {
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
            "无法初始化 115 HTTP 客户端（TLS 初始化失败）",
        )
    })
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
    payload.get(field).and_then(|value| json_u64(Some(value)))
}

fn internal_json(_error: serde_json::Error) -> CloudError {
    CloudError::new(CloudErrorKind::Internal, "无法序列化结果")
}

// —— 错误分类 ——

const AUTH_CODES: &[i64] = &[
    99, 990_001, 40_101_001, 40_101_017, 40_101_032, 40_101_033, 40_101_035, 40_101_037,
    40_101_038, 40_199_002,
];
const RATE_CODES: &[i64] = &[405, 429, 911, 912, 913, 980_010, 980_011];
const NOT_FOUND_CODES: &[i64] = &[5_0001, 5_0003, 5_0015, 70_005, 231_011];

pub(crate) fn check_api_state(value: &Value) -> CloudResult<()> {
    let map = value
        .as_object()
        .ok_or_else(|| provider_changed("115 响应不是对象"))?;
    let state = json_bool(map.get("state"));
    let code = json_i64(map.get("code"))
        .or_else(|| json_i64(map.get("errno")))
        .or_else(|| json_i64(map.get("errNo")));
    let message = json_str(map.get("error"))
        .or_else(|| json_str(map.get("message")))
        .or_else(|| json_str(map.get("msg")))
        .unwrap_or("");
    let errtype = json_str(map.get("errtype")).unwrap_or("");

    if let Some(code) = code {
        if AUTH_CODES.contains(&code) {
            return Err(auth_error(code, message));
        }
        if RATE_CODES.contains(&code) {
            return Err(rate_limited(Some(code), message));
        }
        if NOT_FOUND_CODES.contains(&code) {
            return Err(not_found(code, message));
        }
    }
    if looks_like_risk(errtype) || looks_like_risk(message) {
        return Err(risk_error(message));
    }
    if state == Some(false) {
        let detail = sanitize_detail(message, 120);
        let text = if detail.is_empty() {
            "115 返回失败状态".to_owned()
        } else {
            format!("115 返回失败状态：{detail}")
        };
        let error = CloudError::new(CloudErrorKind::ProviderChanged, text);
        return Err(match code {
            Some(code) => error.with_api_code(code),
            None => error,
        });
    }
    Ok(())
}

fn looks_like_risk(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    [
        "风控", "人机", "验证码", "频繁", "risk", "captcha", "security check",
    ]
    .iter()
    .any(|needle| lower.contains(needle))
}

pub(crate) fn auth_error(code: i64, detail: &str) -> CloudError {
    let detail = sanitize_detail(detail, 100);
    let message = if detail.is_empty() {
        "115 登录已失效，请重新扫码".to_owned()
    } else {
        format!("115 登录已失效，请重新扫码（{detail}）")
    };
    CloudError::new(CloudErrorKind::AuthExpired, message).with_api_code(code)
}

pub(crate) fn rate_limited(code: Option<i64>, detail: &str) -> CloudError {
    let detail = sanitize_detail(detail, 80);
    let message = if detail.is_empty() {
        "115 请求过于频繁，请稍后重试".to_owned()
    } else {
        format!("115 请求过于频繁，请稍后重试（{detail}）")
    };
    let error = CloudError::new(CloudErrorKind::RateLimited, message).retryable();
    match code {
        Some(code) => error.with_api_code(code),
        None => error,
    }
}

pub(crate) fn risk_error(detail: &str) -> CloudError {
    let detail = sanitize_detail(detail, 80);
    let message = if detail.is_empty() {
        "115 触发了风控校验，请稍后在官方客户端重试".to_owned()
    } else {
        format!("115 触发了风控校验，请稍后在官方客户端重试（{detail}）")
    };
    CloudError::new(CloudErrorKind::RiskControl, message)
}

pub(crate) fn not_found(code: i64, detail: &str) -> CloudError {
    let detail = sanitize_detail(detail, 80);
    let message = if detail.is_empty() {
        "115 文件不存在或已删除".to_owned()
    } else {
        format!("115 文件不存在或已删除（{detail}）")
    };
    CloudError::new(CloudErrorKind::NotFound, message).with_api_code(code)
}

pub(crate) fn provider_changed(message: &str) -> CloudError {
    CloudError::new(CloudErrorKind::ProviderChanged, message)
}

fn http_status_error(status: u16) -> CloudError {
    let error = match status {
        300..=399 => provider_changed("115 接口重定向到了其它域名"),
        404 | 405 => provider_changed("115 接口不存在（接口路径可能已变化）"),
        408 => CloudError::new(CloudErrorKind::Timeout, "115 请求超时"),
        429 => rate_limited(None, ""),
        400..=499 => provider_changed("115 拒绝了请求（HTTP 4xx）"),
        _ => CloudError::new(CloudErrorKind::Network, "115 服务暂时不可用").retryable(),
    };
    error.with_status(status)
}

/// 下载/播放 URL 的 host 必须在 115 的已知域名内，拒绝内网与任意 host。
pub(crate) fn trusted_115_url(raw: &str) -> CloudResult<url::Url> {
    let parsed = url::Url::parse(raw)
        .map_err(|_| provider_changed("115 返回的播放地址不是合法 URL"))?;
    let host = parsed
        .host_str()
        .ok_or_else(|| provider_changed("115 返回的播放地址缺少 host"))?
        .to_ascii_lowercase();
    // 单元测试用 127.0.0.1 的 mock 服务器跑中转二跳；只放宽 test 构建。
    #[cfg(test)]
    if host == "127.0.0.1" || host == "localhost" {
        return Ok(parsed);
    }
    if parsed.scheme() != "https" {
        return Err(provider_changed("115 返回的播放地址不是 https"));
    }
    let allowed = ["115.com", "115cdn.com", "115cdn.net"]
        .iter()
        .any(|domain| host == *domain || host.ends_with(&format!(".{domain}")));
    if !allowed {
        return Err(provider_changed("115 返回的播放地址域名不在允许列表"));
    }
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cloud::test_http::{MockServer, Reply};

    #[test]
    fn drain_bounded_stops_at_limit() {
        // 直接断言排空上限：drain_bounded 之后恰好消费 limit+1 字节，
        // 剩余正文仍可读（无界的 response.bytes() 会吃光整个正文）。
        let server = MockServer::start(vec![Reply::text(200, &"x".repeat(64 * 1024))]);
        let client = reqwest::blocking::Client::new();
        let mut response = client.get(server.base()).send().unwrap();
        drain_bounded(&mut response, 1024);
        let mut rest = Vec::new();
        response.read_to_end(&mut rest).unwrap();
        assert_eq!(rest.len(), 64 * 1024 - 1025);
    }

    #[test]
    fn login_app_roundtrips_and_defaults_to_alipaymini() {
        assert_eq!(LoginApp::default(), LoginApp::AlipayMini);
        for app in LoginApp::ALL {
            assert_eq!(LoginApp::from_str(app.as_str()).unwrap(), app);
            assert!(!app.label().is_empty());
        }
        assert_eq!(LoginApp::from_str("TV").unwrap(), LoginApp::Tv);
        assert!(LoginApp::from_str("linux").is_err());
    }

    #[test]
    fn login_apps_json_lists_every_choice() {
        let client = P115::anonymous(test_options("http://127.0.0.1:1")).unwrap();
        let value: Value = serde_json::from_str(&client.call("login_apps", "").unwrap()).unwrap();
        assert_eq!(value["default"], "alipaymini");
        assert_eq!(value["apps"].as_array().unwrap().len(), 7);
        assert_eq!(value["apps"][0]["value"], "alipaymini");
        assert_eq!(value["apps"][0]["default"], true);
    }

    #[test]
    fn payload_validation_does_not_touch_network() {
        let client = P115::anonymous(test_options("http://127.0.0.1:1")).unwrap();
        assert_eq!(
            client.call("qr_poll", "{}").unwrap_err().kind(),
            CloudErrorKind::InvalidInput
        );
        assert_eq!(
            client.call("unknown", "{}").unwrap_err().code(),
            "INVALID_ARGUMENT"
        );
        assert_eq!(
            client.call("qr_start", "[]").unwrap_err().kind(),
            CloudErrorKind::InvalidInput
        );
    }

    #[test]
    fn state_errors_are_classified() {
        let auth = check_api_state(&json!({"state": false, "code": 99})).unwrap_err();
        assert_eq!(auth.code(), "AUTH_EXPIRED");
        let rate = check_api_state(&json!({"state": false, "errno": 912})).unwrap_err();
        assert_eq!(rate.code(), "RATE_LIMITED");
        assert!(rate.is_retryable());
        let risk = check_api_state(&json!({"state": false, "errtype": "风控拦截"})).unwrap_err();
        assert_eq!(risk.code(), "RISK_CONTROL");
        let changed =
            check_api_state(&json!({"state": false, "code": 123456})).unwrap_err();
        assert_eq!(changed.code(), "PROVIDER_CHANGED");
        assert!(check_api_state(&json!({"state": true, "data": []})).is_ok());
        assert!(check_api_state(&json!({"state": 1, "count": 0})).is_ok());
    }

    #[test]
    fn trusted_hosts_only() {
        assert!(trusted_115_url("https://cdnfhnfile.115.com/a").is_ok());
        assert!(trusted_115_url("https://dl302.115.com/a").is_ok());
        assert!(trusted_115_url("https://x.115cdn.com/a").is_ok());
        assert!(trusted_115_url("http://cdnfhnfile.115.com/a").is_err());
        assert!(trusted_115_url("https://10.0.0.1/a").is_err());
        assert!(trusted_115_url("https://115.com.evil.test/a").is_err());
        assert!(trusted_115_url("https://evil115.com/a").is_err());
    }

    #[test]
    fn options_default_to_documented_values() {
        let options = P115Options::default();
        assert_eq!(options.user_agent, DEFAULT_USER_AGENT);
        assert!(options.play_user_agent.is_empty());
        assert_eq!(options.timeout, Duration::from_secs(15));
        assert_eq!(options.connect_timeout, Duration::from_secs(8));
        assert_eq!(options.max_json_bytes, MAX_JSON_BYTES);
        assert_eq!(options.retry.max_attempts, 3);
    }

    pub(crate) fn test_options(base: &str) -> P115Options {
        P115Options {
            endpoints: P115Endpoints {
                qrcode: base.into(),
                passport: base.into(),
                webapi: base.into(),
                my: base.into(),
                proapi: base.into(),
            },
            retry: RetryPolicy {
                max_attempts: 1,
                base_delay: Duration::from_millis(1),
                max_delay: Duration::from_millis(2),
            },
            limiter: Some(Arc::new(RateLimiter::unlimited())),
            timeout: Duration::from_secs(5),
            connect_timeout: Duration::from_secs(2),
            ..Default::default()
        }
    }
}
