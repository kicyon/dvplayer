//! 夸克登录：扫码会话、Cookie 兑换、登录态校验。
//!
//! 扫码流程（Web 接口，非官方 Open API；调研 §4.2）：
//! 1. `GET https://uop.quark.cn/cas/ajax/getTokenForQrcodeLogin`
//!    （`client_id=532&v=1.2&request_id=...`）拿 `data.members.token`；
//!    响应里的 `_UP_SESSION` 等 `Set-Cookie` 必须带回后续轮询；
//! 2. `GET .../getServiceTicketByQrcodeToken` 轮询：
//!    `50004001` 未扫码、`50004003` 已扫码待确认、`2000000` 已确认、
//!    `50004002` 二维码过期、`50004004` 已取消；
//! 3. `GET https://pan.quark.cn/account/info?st=<ticket>&lw=scan` 换 Cookie；
//!    这一步可能 302，且 `Set-Cookie` 在 302 上，所以手动跟随并逐跳收集；
//! 4. 再补一次列表请求，收齐 `drive-pc.quark.cn` 下的 `__puus`。
//!
//! 登录会话放核心侧注册表（最多 4 个、5 分钟），二维码内容由 UI 渲染。

use std::time::Instant;

use reqwest::header::LOCATION;
use serde::Serialize;
use serde_json::{json, Value};
use url::Url;
use zeroize::Zeroizing;

use super::{auth_error, looks_like_risk, provider_changed, risk_error, Credential, Quark};
use crate::cloud::{
    json_bool, json_i64, json_scalar, json_str, sanitize_detail, now_secs, CloudError,
    CloudErrorKind, CloudResult,
};

const QR_SUCCESS: i64 = 2_000_000;
const QR_WAITING: i64 = 50_004_001;
const QR_SCANNED: i64 = 50_004_003;
const QR_EXPIRED: i64 = 50_004_002;
const QR_CANCELED: i64 = 50_004_004;
const MAX_REDIRECTS: usize = 5;

/// 二维码扫码会话。二维码图片由 UI 层根据 `url` 渲染；核心只给文本。
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct QrSession {
    /// 核心侧登录会话 id，后续 `qr_poll` / `qr_exchange` / `qr_cancel` 带回。
    pub session: String,
    /// 二维码内容（`https://su.quark.cn/4_eMHBJ?...`，夸克 App 唤起链接）。
    pub url: String,
    /// 展示给用户的操作提示。
    pub hint: String,
    /// 客户端侧会话有效期建议：5 分钟。二维码自身过期以轮询状态为准。
    pub expires_in_seconds: u64,
}

/// `url` 里带扫码 token、`session` 能驱动 `qr_poll` / `qr_cancel`：与
/// [`Credential`] / [`LoginState`] 一致，Debug 只输出非敏感字段。
impl std::fmt::Debug for QrSession {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("QrSession")
            .field("has_qr_url", &!self.url.is_empty())
            .field("expires_in_seconds", &self.expires_in_seconds)
            .finish_non_exhaustive()
    }
}

/// 扫码状态。JSON 用 snake_case，与调研文档 §5.3 的 FFI 语义一致。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum QrStatus {
    Waiting,
    Scanned,
    Confirmed,
    Expired,
    Canceled,
    Failed,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct QrState {
    pub status: QrStatus,
    pub message: String,
    /// 建议下一次轮询的间隔，避免 UI 打爆二维码接口。
    pub poll_after_ms: u64,
}

/// 登录成功后的账号信息。
#[derive(Clone, Debug, Serialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct LoginAccount {
    pub user_id: String,
    pub user_name: String,
    pub member_type: String,
    pub is_vip: bool,
    pub avatar_url: String,
}

/// 扫码换 Cookie 的完整结果：凭据 + 账号展示信息。
#[derive(Debug)]
pub struct LoginSession {
    pub account: LoginAccount,
    pub credential: Credential,
}

impl LoginSession {
    pub(crate) fn to_json(&self) -> Value {
        json!({
            "cookie": self.credential.cookie_header(),
            "fields": self.credential.field_count(),
            "user_id": self.account.user_id,
            "user_name": self.account.user_name,
            "member_type": self.account.member_type,
            "is_vip": self.account.is_vip,
            "avatar_url": self.account.avatar_url,
            "saved_at": now_secs(),
        })
    }
}

/// 核心侧登录会话状态；`Debug` 不打印 Cookie / token / ticket。
///
/// 评审 #13：token / request_id / service_ticket 用 `Zeroizing` 包装
/// （与 sync 侧入参的 zeroize 惯例一致），Drop 时清零——此前只有 `Credential`
/// 的值清零，这三个明文副本与 `cookie_snapshot` 的临时副本会残留。
pub(crate) struct LoginState {
    pub(crate) token: Zeroizing<String>,
    pub(crate) request_id: Zeroizing<String>,
    pub(crate) cookies: Credential,
    pub(crate) service_ticket: Option<Zeroizing<String>>,
    pub(crate) scanned: bool,
    pub(crate) created: Instant,
}

impl std::fmt::Debug for LoginState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("LoginState")
            .field("cookie_fields", &self.cookies.field_count())
            .field("scanned", &self.scanned)
            .field("confirmed", &self.service_ticket.is_some())
            .finish_non_exhaustive()
    }
}

impl Quark {
    /// 创建扫码会话。返回二维码内容与会话 id，UI 自己渲染二维码。
    pub fn start_qr(&self) -> CloudResult<QrSession> {
        let request_id = super::random_hex(16)?;
        let mut cookies = Credential::empty();
        let base = &self.http.options.endpoints.uop;
        let url = format!("{base}/cas/ajax/getTokenForQrcodeLogin");
        let query = vec![
            ("client_id", "532".to_owned()),
            ("v", "1.2".to_owned()),
            ("request_id", request_id.clone()),
        ];
        let value = self.login_json(&url, &query, &mut cookies)?;
        if json_i64(value.get("status")) != Some(QR_SUCCESS) {
            return Err(qr_flow_error(&value, "获取夸克二维码失败"));
        }
        let token = value
            .get("data")
            .and_then(|data| data.get("members"))
            .and_then(|members| members.get("token"))
            .and_then(|value| json_scalar(Some(value)))
            .filter(|value| !value.is_empty())
            .ok_or_else(|| provider_changed("夸克二维码响应缺少 token"))?;
        let scan_url = build_scan_url(&token);
        let ttl = self.http.options.login_session_ttl;
        let state = LoginState {
            token: Zeroizing::new(token),
            request_id: Zeroizing::new(request_id),
            cookies,
            service_ticket: None,
            scanned: false,
            created: Instant::now(),
        };
        let session = self.register_session(state)?;
        Ok(QrSession {
            session,
            url: scan_url,
            hint: "请用夸克 App 扫码；若手机提示确认，请在 App 里确认".to_owned(),
            expires_in_seconds: ttl.as_secs(),
        })
    }

    /// 轮询扫码状态。网络/解析失败返回错误，二维码过期/取消返回对应
    /// [`QrStatus`]（不是错误）。
    pub fn poll_qr(&self, session: &str) -> CloudResult<QrState> {
        let mut state = self.take_session_state(session)?;
        if state.created.elapsed() > self.http.options.login_session_ttl {
            return Ok(expired_state());
        }
        let outcome = self.poll_state(&mut state);
        match outcome {
            Ok((status, keep)) => {
                if keep {
                    self.restore_session_state(session, state);
                }
                Ok(status)
            }
            Err(error) => {
                self.restore_session_state(session, state);
                Err(error)
            }
        }
    }

    /// 二维码确认后换 Cookie。只能在 `qr_poll` 返回 `Confirmed` 后调用。
    pub fn exchange_qr(&self, session: &str) -> CloudResult<LoginSession> {
        let mut state = self.take_session_state(session)?;
        if state.created.elapsed() > self.http.options.login_session_ttl {
            return Err(CloudError::new(
                CloudErrorKind::AuthExpired,
                "夸克扫码会话已过期，请重新获取二维码",
            ));
        }
        let result = self.exchange_state(&mut state);
        match result {
            Ok(login) => {
                self.remove_session_state(session);
                Ok(login)
            }
            Err(error) => {
                self.restore_session_state(session, state);
                Err(error)
            }
        }
    }

    /// 取消并清理会话；重复取消也返回成功。
    pub fn cancel_qr(&self, session: &str) -> CloudResult<()> {
        self.remove_session_state(session);
        Ok(())
    }

    /// 登录态校验。用 `pan.quark.cn/account/info`（只读，不踢设备）；
    /// 该接口形态变化时退回一次最小列表请求，避免把「接口改版」误报成
    /// 「登录失效」。
    pub fn check_login(&self) -> CloudResult<LoginAccount> {
        let base = &self.http.options.endpoints.pan;
        let url = format!("{base}/account/info");
        let query = vec![("fr", "pc".to_owned()), ("platform", "pc".to_owned())];
        match self.api_get_unchecked(&url, &query) {
            Ok(value) => match parse_account_response(&value) {
                Ok(account) => return Ok(account),
                Err(error) if is_terminal(&error) => return Err(error),
                Err(_) => {}
            },
            Err(error) if is_terminal(&error) => return Err(error),
            Err(_) => {}
        }

        // 回退：能列出根目录就说明 Cookie 仍然有效。
        // 评审 #7：列出成功即视为已登录；凭据缺 `__uid`/`b-user-id` 等账号
        // 字段时账号字段降级为空——列表接口刚刚成功，不能再报「账号接口与
        // 列表接口都不可用」。
        self.list_dir("0", 1, 1, super::QuarkSort::UpdatedAt, false, super::EntryFilter::All)?;
        let user_id = self.credential_user_id().unwrap_or_default();
        Ok(LoginAccount {
            user_name: user_id.clone(),
            user_id,
            ..Default::default()
        })
    }

    fn poll_state(&self, state: &mut LoginState) -> CloudResult<(QrState, bool)> {
        if state.service_ticket.is_some() {
            return Ok((confirmed_state(), true));
        }
        let base = &self.http.options.endpoints.uop;
        let url = format!("{base}/cas/ajax/getServiceTicketByQrcodeToken");
        let query = vec![
            ("client_id", "532".to_owned()),
            ("v", "1.2".to_owned()),
            ("token", state.token.to_string()),
            ("request_id", state.request_id.to_string()),
        ];
        let value = self.login_json(&url, &query, &mut state.cookies)?;
        let status = json_i64(value.get("status")).unwrap_or(0);
        let remote_message = json_str(value.get("message")).unwrap_or("");
        let state_out = match status {
            QR_SUCCESS => {
                let ticket = value
                    .get("data")
                    .and_then(|data| data.get("members"))
                    .and_then(|members| members.get("service_ticket"))
                    .and_then(|value| json_scalar(Some(value)))
                    .filter(|value| !value.is_empty())
                    .ok_or_else(|| provider_changed("夸克扫码成功但未返回 service_ticket"))?;
                state.service_ticket = Some(Zeroizing::new(ticket));
                confirmed_state()
            }
            QR_WAITING => QrState {
                status: QrStatus::Waiting,
                message: "等待手机夸克 App 扫描二维码".to_owned(),
                poll_after_ms: 1_500,
            },
            QR_SCANNED => {
                state.scanned = true;
                QrState {
                    status: QrStatus::Scanned,
                    message: "已扫码，请在夸克 App 里点击确认".to_owned(),
                    poll_after_ms: 1_200,
                }
            }
            QR_EXPIRED => expired_state(),
            QR_CANCELED => QrState {
                status: QrStatus::Canceled,
                message: "已在手机端取消登录".to_owned(),
                poll_after_ms: 0,
            },
            other => {
                let detail = sanitize_detail(remote_message, 100);
                let message = if detail.is_empty() {
                    format!("扫码失败（status={other}）")
                } else {
                    format!("扫码失败（status={other}）：{detail}")
                };
                QrState {
                    status: QrStatus::Failed,
                    message,
                    poll_after_ms: 2_000,
                }
            }
        };
        let keep = !matches!(state_out.status, QrStatus::Expired | QrStatus::Canceled);
        Ok((state_out, keep))
    }

    fn exchange_state(&self, state: &mut LoginState) -> CloudResult<LoginSession> {
        let ticket = state
            .service_ticket
            .take()
            .ok_or_else(|| CloudError::invalid_input("session（尚未确认扫码）"))?;
        let result = self.exchange_ticket(&ticket, state);
        match result {
            Ok(login) => Ok(login),
            Err(error) => {
                state.service_ticket = Some(ticket);
                Err(error)
            }
        }
    }

    fn exchange_ticket(
        &self,
        ticket: &str,
        state: &mut LoginState,
    ) -> CloudResult<LoginSession> {
        let endpoints = self.http.options.endpoints.clone();
        let account_url = format!("{}/account/info", endpoints.pan);
        let account_value = self.login_get_follow(
            &account_url,
            &[("st", ticket), ("lw", "scan")],
            &mut state.cookies,
        )?;
        let account = parse_account_response(&account_value)?;

        // 换 Cookie 后再补一次最小列表请求：rclone 的实现说明最终凭据
        // 要等这一步之后才收齐（`__puus` 在列表响应里下发）。
        let list_url = format!("{}/1/clouddrive/file/sort", endpoints.drive);
        let query = vec![
            ("pr", "ucpro".to_owned()),
            ("fr", "pc".to_owned()),
            ("uc_param_str", String::new()),
            ("pdir_fid", "0".to_owned()),
            ("_page", "1".to_owned()),
            ("_size", "1".to_owned()),
            ("_fetch_total", "1".to_owned()),
        ];
        let list_value = self.login_json(&list_url, &query, &mut state.cookies)?;
        super::check_api_state(&list_value, Some(200))?;

        if !state.cookies.has_auth_cookie() {
            return Err(provider_changed(
                "夸克登录没有返回会话 Cookie（__pus/__puus/ctoken）",
            ));
        }
        let credential = std::mem::replace(&mut state.cookies, Credential::empty());
        Ok(LoginSession { account, credential })
    }

    fn login_json(
        &self,
        url: &str,
        query: &[(&str, String)],
        cookies: &mut Credential,
    ) -> CloudResult<Value> {
        self.login_json_with(&self.http.api, url, query, cookies)
    }

    fn login_json_with(
        &self,
        client: &reqwest::blocking::Client,
        url: &str,
        query: &[(&str, String)],
        cookies: &mut Credential,
    ) -> CloudResult<Value> {
        let header = cookie_header(cookies);
        let response = self.send(header.as_deref(), || {
            let mut request = client.get(url);
            if !query.is_empty() {
                request = request.query(query);
            }
            request
        })?;
        cookies.merge_set_cookie_headers(response.headers());
        self.read_json(response, false)
    }

    /// `pan.quark.cn/account/info` 会 302；`Set-Cookie` 挂在 302 上，
    /// 所以用不自动跟随的客户端，手动校验并逐跳收集。
    fn login_get_follow(
        &self,
        url: &str,
        query: &[(&str, &str)],
        cookies: &mut Credential,
    ) -> CloudResult<Value> {
        let mut current = if query.is_empty() {
            url.to_owned()
        } else {
            let mut parsed = Url::parse(url)
                .map_err(|_| CloudError::invalid_input("登录地址"))?;
            for (key, value) in query {
                parsed.query_pairs_mut().append_pair(key, value);
            }
            parsed.to_string()
        };
        for _ in 0..=MAX_REDIRECTS {
            let header = cookie_header(cookies);
            let response = self.send(header.as_deref(), || {
                self.http.raw.get(&current)
            })?;
            cookies.merge_set_cookie_headers(response.headers());
            if response.status().is_redirection() {
                let location = response
                    .headers()
                    .get(LOCATION)
                    .and_then(|value| value.to_str().ok())
                    .ok_or_else(|| provider_changed("夸克登录重定向缺少 Location"))?;
                let base = Url::parse(&current)
                    .map_err(|_| provider_changed("夸克登录返回了非法 URL"))?;
                let next = base
                    .join(location)
                    .map_err(|_| provider_changed("夸克登录返回了非法重定向地址"))?;
                if !super::redirect_allowed(&self.http.options.endpoints, &next) {
                    return Err(provider_changed("夸克登录重定向到了未授权域名"));
                }
                current = next.to_string();
                continue;
            }
            return self.read_json(response, false);
        }
        Err(provider_changed("夸克登录重定向次数过多"))
    }
}

/// 便捷函数：用一段粘贴的 Cookie 校验登录态。
pub fn check_login_cookie(raw: &str, options: super::QuarkOptions) -> CloudResult<LoginAccount> {
    let credential = Credential::parse(raw)?;
    Quark::with_credential(credential, options)?.check_login()
}

fn cookie_header(cookies: &Credential) -> Option<String> {
    if cookies.field_count() == 0 {
        None
    } else {
        Some(cookies.cookie_header())
    }
}

fn build_scan_url(token: &str) -> String {
    let mut url = Url::parse("https://su.quark.cn/4_eMHBJ").expect("static scan url");
    url.query_pairs_mut()
        .append_pair("token", token)
        .append_pair("client_id", "532")
        .append_pair("ssb", "weblogin")
        .append_pair("uc_param_str", "")
        .append_pair(
            "uc_biz_str",
            "S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0",
        );
    url.to_string()
}

fn qr_flow_error(value: &Value, fallback: &str) -> CloudError {
    let status = json_i64(value.get("status")).unwrap_or(0);
    let message = json_str(value.get("message")).unwrap_or("");
    if looks_like_risk(message) {
        return risk_error(message);
    }
    let detail = sanitize_detail(message, 100);
    let text = if detail.is_empty() || detail.eq_ignore_ascii_case("ok") {
        format!("{fallback}（status={status}）")
    } else {
        format!("{fallback}（status={status}）：{detail}")
    };
    CloudError::new(CloudErrorKind::ProviderChanged, text)
}

fn confirmed_state() -> QrState {
    QrState {
        status: QrStatus::Confirmed,
        message: "手机已确认，正在换取登录 Cookie".to_owned(),
        poll_after_ms: 0,
    }
}

fn expired_state() -> QrState {
    QrState {
        status: QrStatus::Expired,
        message: "二维码已过期，请刷新".to_owned(),
        poll_after_ms: 0,
    }
}

fn parse_account_response(value: &Value) -> CloudResult<LoginAccount> {
    let map = value
        .as_object()
        .ok_or_else(|| provider_changed("夸克账号接口返回非对象 JSON"))?;
    let success = json_bool(map.get("success"));
    let code = json_str(map.get("code")).unwrap_or("");
    let message = json_str(map.get("msg"))
        .or_else(|| json_str(map.get("message")))
        .unwrap_or("");
    if success != Some(true) {
        return Err(classify_account_failure(code, message));
    }
    let data = map
        .get("data")
        .and_then(Value::as_object)
        .ok_or_else(|| {
            CloudError::new(CloudErrorKind::InvalidResponse, "夸克账号接口缺少 data")
        })?;
    let user_id = ["user_id", "uid", "userId"]
        .iter()
        .find_map(|key| data.get(*key).and_then(|value| json_scalar(Some(value))))
        .unwrap_or_default();
    let user_name = ["nickname", "user_name", "name"]
        .iter()
        .find_map(|key| json_str(data.get(*key)))
        .filter(|value| !value.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| user_id.clone());
    if user_id.is_empty() && user_name.is_empty() {
        return Err(CloudError::new(
            CloudErrorKind::InvalidResponse,
            "夸克账号信息缺少账号字段",
        ));
    }
    let member_type = json_str(data.get("member_type"))
        .unwrap_or("")
        .to_owned();
    let avatar_url = json_str(data.get("avatar_url")).unwrap_or("").to_owned();
    let is_vip = json_bool(data.get("is_vip").or_else(|| data.get("vip")))
        .unwrap_or_else(|| member_type.to_ascii_lowercase().contains("vip"));
    Ok(LoginAccount {
        user_id,
        user_name,
        member_type,
        is_vip,
        avatar_url,
    })
}

fn classify_account_failure(code: &str, message: &str) -> CloudError {
    let text = format!("{code} {message}");
    let lower = text.to_ascii_lowercase();
    if [
        "auth",
        "login",
        "未登录",
        "登录",
        "expired",
        "invalid service ticket",
        "token",
        "401",
    ]
    .iter()
    .any(|needle| lower.contains(needle))
    {
        return auth_error(None, message);
    }
    if looks_like_risk(message) {
        return risk_error(message);
    }
    let detail = sanitize_detail(message, 120);
    let text = if detail.is_empty() {
        "夸克账号接口返回失败".to_owned()
    } else {
        format!("夸克账号接口返回失败：{detail}")
    };
    CloudError::new(CloudErrorKind::ProviderChanged, text)
}

fn is_terminal(error: &CloudError) -> bool {
    matches!(
        error.kind(),
        CloudErrorKind::AuthExpired
            | CloudErrorKind::RateLimited
            | CloudErrorKind::RiskControl
            | CloudErrorKind::Timeout
            | CloudErrorKind::TooLarge
    )
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::time::Duration;

    use super::*;
    use crate::cloud::test_http::{MockServer, Reply};
    use crate::cloud::quark::{QuarkEndpoints, QuarkOptions};
    use crate::cloud::{RateLimiter, RetryPolicy};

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
        Quark::anonymous(options(server)).unwrap()
    }

    fn cookie_reply(body: &str, set_cookies: &[&str]) -> Reply {
        let mut reply = Reply::json(200, body);
        for cookie in set_cookies {
            reply
                .headers
                .push(("Set-Cookie".to_owned(), (*cookie).to_owned()));
        }
        reply
    }

    #[test]
    fn qr_start_returns_scan_url_and_keeps_session_cookie() {
        let server = MockServer::start(vec![
            cookie_reply(
                r#"{"status":2000000,"message":"ok","data":{"members":{"token":"tok en"}}}"#,
                &["_UP_SESSION=pending; Path=/; HttpOnly"],
            ),
            cookie_reply(
                r#"{"status":50004001,"message":"Query result is empty"}"#,
                &[],
            ),
        ]);
        let client = client(&server);
        let session = client.start_qr().unwrap();
        assert!(!session.session.is_empty());
        assert!(session.url.starts_with("https://su.quark.cn/4_eMHBJ?"));
        assert!(session.url.contains("token=tok+en"));
        assert!(session.url.contains("uc_biz_str=S%3Acustom"));
        assert!(session.hint.contains("夸克 App"));
        assert_eq!(session.expires_in_seconds, 300);

        let waiting = client.poll_qr(&session.session).unwrap();
        assert_eq!(waiting.status, QrStatus::Waiting);
        let requests = server.requests();
        assert_eq!(requests.len(), 2);
        assert_eq!(
            requests[1].headers.get("cookie").map(String::as_str),
            Some("_UP_SESSION=pending")
        );
        assert!(requests[0].path.contains("getTokenForQrcodeLogin"));
        assert!(requests[1].path.contains("getServiceTicketByQrcodeToken"));
    }

    #[test]
    fn qr_poll_maps_every_state() {
        let replies = vec![
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"tok"}}}"#,
            ),
            cookie_reply(r#"{"status":50004001}"#, &[]),
            cookie_reply(r#"{"status":50004003}"#, &[]),
            cookie_reply(
                r#"{"status":2000000,"data":{"members":{"service_ticket":"ticket-one"}}}"#,
                &[],
            ),
        ];
        let server = MockServer::start(replies);
        let client = client(&server);
        let session = client.start_qr().unwrap();

        assert_eq!(
            client.poll_qr(&session.session).unwrap().status,
            QrStatus::Waiting
        );
        assert_eq!(
            client.poll_qr(&session.session).unwrap().status,
            QrStatus::Scanned
        );
        assert_eq!(
            client.poll_qr(&session.session).unwrap().status,
            QrStatus::Confirmed
        );
        // 已确认后不再打接口，直接返回 Confirmed。
        assert_eq!(
            client.poll_qr(&session.session).unwrap().status,
            QrStatus::Confirmed
        );
        let requests_before = server.requests().len();
        assert_eq!(requests_before, 4);
    }

    #[test]
    fn qr_poll_expired_and_canceled_end_sessions() {
        for (code, expected) in [
            (50004002, QrStatus::Expired),
            (50004004, QrStatus::Canceled),
            (50009998, QrStatus::Failed),
        ] {
            let server = MockServer::start(vec![
                Reply::json(
                    200,
                    r#"{"status":2000000,"data":{"members":{"token":"tok"}}}"#,
                ),
                Reply::json(200, &format!(r#"{{"status":{code}}}"#)),
            ]);
            let client = client(&server);
            let session = client.start_qr().unwrap();
            assert_eq!(client.poll_qr(&session.session).unwrap().status, expected);
            if expected != QrStatus::Failed {
                assert_eq!(
                    client.poll_qr(&session.session).unwrap_err().code(),
                    "INVALID_ARGUMENT"
                );
            }
        }
    }

    #[test]
    fn qr_session_ttl_expires() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"status":2000000,"data":{"members":{"token":"tok"}}}"#,
        )]);
        let mut opts = options(&server);
        opts.login_session_ttl = Duration::from_millis(1);
        let client = Quark::anonymous(opts).unwrap();
        let session = client.start_qr().unwrap();
        std::thread::sleep(Duration::from_millis(10));
        assert_eq!(client.poll_qr(&session.session).unwrap().status, QrStatus::Expired);
        // 评审 #12 分诊记录：TTL 过期的会话在 poll 时即被主动删除
        // （take_session_state 先移除、过期分支不回填），session_count
        // 直接钉住；后面的 exchange INVALID_ARGUMENT 是同一事实的间接证据。
        assert_eq!(client.session_count(), 0);
        assert_eq!(
            client.exchange_qr(&session.session).unwrap_err().code(),
            "INVALID_ARGUMENT"
        );
    }

    #[test]
    fn qr_sessions_are_capped_at_four() {
        let server = MockServer::start(vec![
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"one"}}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"two"}}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"three"}}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"four"}}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"five"}}}"#,
            ),
        ]);
        let client = client(&server);
        let first = client.start_qr().unwrap();
        for _ in 0..4 {
            client.start_qr().unwrap();
        }
        assert_eq!(
            client.poll_qr(&first.session).unwrap_err().code(),
            "INVALID_ARGUMENT"
        );
    }

    #[test]
    fn exchange_collects_cookies_across_redirect_and_hosts() {
        let pan = MockServer::start(vec![
            Reply::redirect(
                302,
                "/login/landing",
                &[("Set-Cookie", "__pus=pus-one; Path=/; HttpOnly")],
            ),
            Reply::json(
                200,
                r#"{"success":true,"code":"OK","data":{"user_id":123,"nickname":"阿夸","member_type":"VIP"}}"#,
            )
            .with_headers(&[("Set-Cookie", "__puus=puus-one; Path=/")]),
        ]);
        let drive = MockServer::start(vec![Reply::json(
            200,
            r#"{"status":200,"code":0,"message":"ok","data":{"list":[]}}"#,
        )
        .with_headers(&[("Set-Cookie", "ctoken=ctoken-one; Path=/")])]);
        let mut opts = options(&pan);
        opts.endpoints.pan = pan.base().to_owned();
        opts.endpoints.drive = drive.base().to_owned();
        opts.endpoints.uop = pan.base().to_owned();
        let client = Quark::anonymous(opts).unwrap();
        // 直接塞入一个已确认的会话，模拟上一轮 qr_poll。
        let state = LoginState {
            token: Zeroizing::new("token".to_owned()),
            request_id: Zeroizing::new("req".to_owned()),
            cookies: Credential::from_session_fields(vec![(
                "_UP_SESSION".to_owned(),
                "pending".to_owned(),
            )]),
            service_ticket: Some(Zeroizing::new("ticket-one".to_owned())),
            scanned: true,
            created: Instant::now(),
        };
        let session = client.register_session(state).unwrap();
        let login = client.exchange_qr(&session).unwrap();
        assert_eq!(login.account.user_id, "123");
        assert_eq!(login.account.user_name, "阿夸");
        assert!(login.account.is_vip);
        let header = login.credential.cookie_header();
        assert!(header.contains("_UP_SESSION=pending"));
        assert!(header.contains("__pus=pus-one"));
        assert!(header.contains("__puus=puus-one"));
        assert!(header.contains("ctoken=ctoken-one"));
        assert_eq!(login.credential.field_count(), 4);

        let pan_requests = pan.requests();
        assert_eq!(pan_requests.len(), 2);
        assert!(pan_requests[0].path.contains("st=ticket-one"));
        assert!(pan_requests[1].headers["cookie"].contains("__pus=pus-one"));
        let drive_requests = drive.requests();
        assert!(drive_requests[0].headers["cookie"].contains("__pus=pus-one"));
    }

    #[test]
    fn exchange_rejects_unconfirmed_and_bad_account() {
        let server = MockServer::start(vec![
            Reply::json(200, r#"{"success":false,"code":"AUTH_ERROR:50051","msg":"Invalid service ticket"}"#),
        ]);
        let client = client(&server);
        let state = LoginState {
            token: Zeroizing::new("token".to_owned()),
            request_id: Zeroizing::new("req".to_owned()),
            cookies: Credential::empty(),
            service_ticket: None,
            scanned: false,
            created: Instant::now(),
        };
        let session = client.register_session(state).unwrap();
        assert_eq!(
            client.exchange_qr(&session).unwrap_err().kind(),
            CloudErrorKind::InvalidInput
        );

        let state = LoginState {
            token: Zeroizing::new("token".to_owned()),
            request_id: Zeroizing::new("req".to_owned()),
            cookies: Credential::empty(),
            service_ticket: Some(Zeroizing::new("ticket".to_owned())),
            scanned: true,
            created: Instant::now(),
        };
        let session = client.register_session(state).unwrap();
        let error = client.exchange_qr(&session).unwrap_err();
        assert_eq!(error.code(), "AUTH_EXPIRED");
    }

    #[test]
    fn check_login_parses_account_and_uses_cookie() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"success":true,"code":"OK","data":{"user_id":"42","nickname":"Quark User","member_type":"NORMAL"}}"#,
        )]);
        let client = Quark::with_credential(
            Credential::parse("__puus=session-cookie; __uid=42").unwrap(),
            options(&server),
        )
        .unwrap();
        let account = client.check_login().unwrap();
        assert_eq!(account.user_id, "42");
        assert_eq!(account.user_name, "Quark User");
        assert!(!account.is_vip);
        let request = &server.requests()[0];
        assert!(request.headers["cookie"].contains("__puus=session-cookie"));
        assert!(request.path.contains("platform=pc"));
    }

    #[test]
    fn check_login_falls_back_to_listing() {
        let server = MockServer::start(vec![
            Reply::json(200, r#"{"unexpected":"shape"}"#),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[]},"metadata":{"_total":0}}"#,
            ),
        ]);
        let client = Quark::with_credential(
            Credential::parse("__puus=one; __uid=777").unwrap(),
            options(&server),
        )
        .unwrap();
        let account = client.check_login().unwrap();
        assert_eq!(account.user_id, "777");
        assert_eq!(server.requests().len(), 2);
        assert!(server.requests()[1].path.contains("_size=1"));
    }

    #[test]
    fn check_login_fallback_accepts_cookie_without_account_fields() {
        // 评审 #7：列出成功即视为已登录。合法 Cookie 缺 `__uid`/`b-user-id`
        // 时不得判校验失败，也不能在列表接口刚成功时报「账号接口与列表接口
        // 都不可用」；账号字段降级为空。
        let server = MockServer::start(vec![
            Reply::json(200, r#"{"unexpected":"shape"}"#),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[]},"metadata":{"_total":0}}"#,
            ),
        ]);
        let client = Quark::with_credential(
            Credential::parse("__puus=without-account-fields").unwrap(),
            options(&server),
        )
        .unwrap();
        let account = client.check_login().unwrap();
        assert!(account.user_id.is_empty());
        assert!(account.user_name.is_empty());
        assert_eq!(server.requests().len(), 2);
    }

    #[test]
    fn check_login_reports_auth_failure_without_retry() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"success":false,"code":"AUTH_ERROR:50051","msg":"未登录"}"#,
        )]);
        let client = Quark::with_credential(
            Credential::parse("__puus=one").unwrap(),
            options(&server),
        )
        .unwrap();
        let error = client.check_login().unwrap_err();
        assert_eq!(error.code(), "AUTH_EXPIRED");
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn qr_poll_rotates_session_cookie_for_exchange() {
        let server = MockServer::start(vec![
            cookie_reply(
                r#"{"status":2000000,"data":{"members":{"token":"tok"}}}"#,
                &["_UP_SESSION=first; Path=/"],
            ),
            cookie_reply(
                r#"{"status":2000000,"data":{"members":{"service_ticket":"ticket"}}}"#,
                &["_UP_SESSION=second; Path=/"],
            ),
            Reply::json(
                200,
                r#"{"success":true,"code":"OK","data":{"user_id":"42","nickname":"阿夸"}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[]},"metadata":{"_total":0}}"#,
            )
            .with_headers(&[("Set-Cookie", "__puus=session; Path=/")]),
        ]);
        let client = client(&server);
        let session = client.start_qr().unwrap();
        assert_eq!(
            client.poll_qr(&session.session).unwrap().status,
            QrStatus::Confirmed
        );
        let login = client.exchange_qr(&session.session).unwrap();
        assert!(login.credential.cookie_header().contains("_UP_SESSION=second"));
        let requests = server.requests();
        assert!(requests[2].headers["cookie"].contains("_UP_SESSION=second"));
    }

    #[test]
    fn exchange_rejects_untrusted_redirect() {
        let server = MockServer::start(vec![Reply::redirect(
            302,
            "https://evil.test/landing",
            &[("Set-Cookie", "__pus=leak; Path=/")],
        )]);
        let client = client(&server);
        let state = LoginState {
            token: Zeroizing::new("token".to_owned()),
            request_id: Zeroizing::new("req".to_owned()),
            cookies: Credential::empty(),
            service_ticket: Some(Zeroizing::new("ticket".to_owned())),
            scanned: true,
            created: Instant::now(),
        };
        let session = client.register_session(state).unwrap();
        let error = client.exchange_qr(&session).unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn exchange_requires_auth_cookie() {
        let server = MockServer::start(vec![
            Reply::json(
                200,
                r#"{"success":true,"code":"OK","data":{"user_id":"42","nickname":"阿夸"}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":200,"code":0,"data":{"list":[]},"metadata":{"_total":0}}"#,
            ),
        ]);
        let client = client(&server);
        let state = LoginState {
            token: Zeroizing::new("token".to_owned()),
            request_id: Zeroizing::new("req".to_owned()),
            cookies: Credential::empty(),
            service_ticket: Some(Zeroizing::new("ticket".to_owned())),
            scanned: true,
            created: Instant::now(),
        };
        let session = client.register_session(state).unwrap();
        let error = client.exchange_qr(&session).unwrap_err();
        assert_eq!(error.code(), "PROVIDER_CHANGED");
        assert!(error.message().contains("__puus"));
    }

    #[test]
    fn qr_failure_message_is_sanitized() {
        let server = MockServer::start(vec![
            Reply::json(
                200,
                r#"{"status":2000000,"data":{"members":{"token":"tok"}}}"#,
            ),
            Reply::json(
                200,
                r#"{"status":50009999,"message":"bad __puus=secret"}"#,
            ),
        ]);
        let client = client(&server);
        let session = client.start_qr().unwrap();
        let state = client.poll_qr(&session.session).unwrap();
        assert!(!state.message.contains("secret"));
    }

    #[test]
    fn check_login_cookie_helper_rejects_bad_input() {
        let server = MockServer::start(vec![]);
        let error = check_login_cookie("no auth=1", options(&server)).unwrap_err();
        assert_eq!(error.code(), "INVALID_ARGUMENT");
    }

    #[test]
    fn qr_session_debug_never_prints_token_or_session() {
        // QrSession 的 url 带扫码 token、session 能驱动 qr_poll / qr_cancel：
        // Debug 不得输出（评审 #6，对齐 Credential / LoginState 的脱敏约定）。
        let session = QrSession {
            session: "SESS-SECRET-1".to_owned(),
            url: "https://su.quark.cn/4_eMHBJ?token=TOKEN-SECRET-2".to_owned(),
            hint: "hint".to_owned(),
            expires_in_seconds: 300,
        };
        let text = format!("{session:?}");
        assert!(!text.contains("TOKEN-SECRET-2"));
        assert!(!text.contains("su.quark.cn"));
        assert!(!text.contains("SESS-SECRET-1"));
        assert!(text.contains("expires_in_seconds"));
    }

    #[test]
    fn login_state_debug_never_prints_secrets() {
        // 评审 #13：token / request_id / service_ticket 用 Zeroizing 包装、
        // cookie_snapshot 的临时副本同口径清零；Debug 契约保持不输出任何
        // 明文（对齐 Credential / QrSession 的脱敏约定）。
        let state = LoginState {
            token: Zeroizing::new("TOKEN-SECRET".to_owned()),
            request_id: Zeroizing::new("REQ-SECRET".to_owned()),
            cookies: Credential::parse("__puus=COOKIE-SECRET").unwrap(),
            service_ticket: Some(Zeroizing::new("TICKET-SECRET".to_owned())),
            scanned: true,
            created: Instant::now(),
        };
        let text = format!("{state:?}");
        assert!(!text.contains("TOKEN-SECRET"));
        assert!(!text.contains("REQ-SECRET"));
        assert!(!text.contains("TICKET-SECRET"));
        assert!(!text.contains("COOKIE-SECRET"));
        assert!(text.contains("cookie_fields"));
    }

}
