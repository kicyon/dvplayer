//! 网盘扫码登录会话（FFI 与核心内部共用）。
//!
//! 三端只负责画二维码、按 `pollAfterMs` 轮询；会话表、二维码矩阵、
//! Cookie 兑换与失效清理都在这里，模式与 Plex 的 start/poll/cancel 一致。
//! 会话最多 4 个、5 分钟，超时或取消后释放。

use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

use qrcodegen::{QrCode, QrCodeEcc};
use serde::Serialize;

use crate::cloud::p115::{
    self, LoginApp, P115, P115Options, QrSession as P115QrSession, QrStatus as P115QrStatus,
};
use crate::cloud::quark::{self, Quark, QuarkOptions, QrStatus as QuarkQrStatus};
use crate::cloud::{CloudError, CloudErrorKind, CloudResult};

use super::credential::CredentialFile;

const SESSION_TTL: Duration = Duration::from_secs(300);
const MAX_SESSIONS: usize = 4;

/// 二维码矩阵。三端用 Canvas 画方块，不在核心里编码图片。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct QrView {
    pub size: i32,
    /// 每行一个字符串，`1` = 深色模块。
    pub rows: Vec<String>,
}

/// 115 的可选登录端（夸克为空表）。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LoginAppView {
    pub id: String,
    pub label: String,
    pub recommended: bool,
}

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudAccount {
    pub user_id: String,
    pub user_name: String,
    pub is_vip: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub member_type: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avatar_url: Option<String>,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StartView {
    /// Cookie 直登时为空。
    pub session: String,
    pub kind: String,
    /// `waiting` / `authorized`。
    pub state: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub qr: Option<QrView>,
    pub hint: String,
    pub poll_after_ms: u64,
    pub expires_in_ms: u64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub app: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub app_label: String,
    #[serde(default)]
    pub apps: Vec<LoginAppView>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub account: Option<CloudAccount>,
    /// 不透明凭据 JSON，三端写安全存储；不打印、不进日志。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub credential: Option<String>,
}

/// 手写 Debug：`credential` 就是 Cookie 本体，`{:?}` 绝不能输出明文
/// （与 [`super::credential::CredentialFile`] 同一套脱敏口径）。
impl std::fmt::Debug for StartView {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("StartView")
            .field("session", &self.session)
            .field("kind", &self.kind)
            .field("state", &self.state)
            .field("qr", &self.qr)
            .field("hint", &self.hint)
            .field("poll_after_ms", &self.poll_after_ms)
            .field("expires_in_ms", &self.expires_in_ms)
            .field("app", &self.app)
            .field("app_label", &self.app_label)
            .field("apps", &self.apps)
            .field("account", &self.account)
            .field("credential", &self.credential.as_ref().map(|_| "<redacted>"))
            .finish()
    }
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PollView {
    pub state: String,
    pub message: String,
    pub poll_after_ms: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub account: Option<CloudAccount>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub credential: Option<String>,
}

/// 手写 Debug：同 [`StartView`]，`credential` 只输出占位符。
impl std::fmt::Debug for PollView {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PollView")
            .field("state", &self.state)
            .field("message", &self.message)
            .field("poll_after_ms", &self.poll_after_ms)
            .field("account", &self.account)
            .field("credential", &self.credential.as_ref().map(|_| "<redacted>"))
            .finish()
    }
}

struct SessionEntry {
    session: Session,
    created: Instant,
}

enum Session {
    P115 {
        client: P115,
        qr: P115QrSession,
    },
    Quark {
        client: Quark,
        id: String,
    },
}

fn registry() -> &'static Mutex<HashMap<String, SessionEntry>> {
    static SESSIONS: LazyLock<Mutex<HashMap<String, SessionEntry>>> =
        LazyLock::new(|| Mutex::new(HashMap::new()));
    &SESSIONS
}

fn lock() -> std::sync::MutexGuard<'static, HashMap<String, SessionEntry>> {
    registry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn random_id() -> CloudResult<String> {
    use std::fmt::Write as _;
    let mut buffer = [0u8; 12];
    getrandom::fill(&mut buffer)
        .map_err(|_| CloudError::new(CloudErrorKind::Internal, "无法生成登录会话 id"))?;
    let mut out = String::with_capacity(buffer.len() * 2);
    for byte in buffer {
        let _ = write!(out, "{byte:02x}");
    }
    Ok(out)
}

fn qr_view(text: &str) -> Option<QrView> {
    let code = QrCode::encode_text(text, QrCodeEcc::Medium).ok()?;
    let size = code.size();
    let mut rows = Vec::with_capacity(size as usize);
    for y in 0..size {
        let mut row = String::with_capacity(size as usize);
        for x in 0..size {
            row.push(if code.get_module(x, y) { '1' } else { '0' });
        }
        rows.push(row);
    }
    Some(QrView { size, rows })
}

fn p115_apps() -> Vec<LoginAppView> {
    LoginApp::ALL
        .iter()
        .map(|app| LoginAppView {
            id: app.as_str().to_owned(),
            label: app.label().to_owned(),
            recommended: *app == LoginApp::default(),
        })
        .collect()
}

fn p115_account(account: p115::LoginAccount, user_id: String) -> CloudAccount {
    CloudAccount {
        user_id: if account.user_id.is_empty() {
            user_id
        } else {
            account.user_id
        },
        user_name: account.user_name,
        is_vip: account.is_vip,
        member_type: None,
        avatar_url: None,
    }
}

fn p115_credential(
    cookie: String,
    account: &CloudAccount,
    app: LoginApp,
) -> CloudResult<String> {
    Ok(CredentialFile::new(
        "p115",
        cookie,
        account.user_name.clone(),
        account.user_id.clone(),
        app.as_str().to_owned(),
    )
    .to_json())
}

fn quark_account(account: quark::LoginAccount, user_id: String) -> CloudAccount {
    CloudAccount {
        user_id: if account.user_id.is_empty() {
            user_id
        } else {
            account.user_id
        },
        user_name: account.user_name,
        is_vip: account.is_vip,
        member_type: (!account.member_type.is_empty()).then_some(account.member_type),
        avatar_url: (!account.avatar_url.is_empty()).then_some(account.avatar_url),
    }
}

fn quark_credential(cookie: String, account: &CloudAccount) -> CloudResult<String> {
    Ok(CredentialFile::new(
        "quark",
        cookie,
        account.user_name.clone(),
        account.user_id.clone(),
        String::new(),
    )
    .to_json())
}

fn prune_locked(sessions: &mut HashMap<String, SessionEntry>) {
    sessions.retain(|_, entry| entry.created.elapsed() < SESSION_TTL);
    while sessions.len() >= MAX_SESSIONS {
        let Some(oldest) = sessions
            .iter()
            .min_by_key(|(_, entry)| entry.created)
            .map(|(id, _)| id.clone())
        else {
            break;
        };
        sessions.remove(&oldest);
    }
}

/// 开始登录。`cookie` 非空时直接校验并返回 `authorized`，不生成二维码。
pub fn start(kind: &str, app: &str, cookie: &str, proxy: &str) -> CloudResult<StartView> {
    let kind = kind.trim().to_ascii_lowercase();
    match kind.as_str() {
        "p115" => start_p115(app, cookie, proxy),
        "quark" => start_quark(cookie, proxy),
        other => Err(CloudError::invalid_input(&format!("网盘类型 {other}"))),
    }
}

fn start_p115(app: &str, cookie: &str, proxy: &str) -> CloudResult<StartView> {
    let login_app = LoginApp::from_str(app)?;
    let options = P115Options {
        proxy: proxy.trim().to_owned(),
        ..P115Options::default()
    };
    let cookie = cookie.trim();
    if !cookie.is_empty() {
        let credential = p115::Credential::parse(cookie)?;
        let canonical = credential.cookie_header();
        let client = P115::with_credential(credential, options)?;
        let account = client.check_login()?;
        let account = p115_account(account, String::new());
        let credential = p115_credential(canonical, &account, login_app)?;
        return Ok(StartView {
            session: String::new(),
            kind: "p115".to_owned(),
            state: "authorized".to_owned(),
            qr: None,
            hint: "已用粘贴的 Cookie 登录 115。".to_owned(),
            poll_after_ms: 0,
            expires_in_ms: 0,
            app: login_app.as_str().to_owned(),
            app_label: login_app.label().to_owned(),
            apps: p115_apps(),
            account: Some(account),
            credential: Some(credential),
        });
    }

    let client = P115::anonymous(options)?;
    let qr = client.start_qr(login_app)?;
    let view = qr_view(&qr.url).ok_or_else(|| {
        CloudError::new(CloudErrorKind::Internal, "二维码内容无法编码")
    })?;
    let hint = if login_app == LoginApp::Web {
        "用 115 网页端或 115 App 扫码；网页端登录会与浏览器里的 115 互踢。".to_owned()
    } else {
        "用 115 App 扫码；同一登录端的旧设备会被踢下线。".to_owned()
    };
    let session_id = format!("p115-{}", random_id()?);
    {
        let mut sessions = lock();
        prune_locked(&mut sessions);
        sessions.insert(
            session_id.clone(),
            SessionEntry {
                session: Session::P115 { client, qr: qr.clone() },
                created: Instant::now(),
            },
        );
    }
    Ok(StartView {
        session: session_id,
        kind: "p115".to_owned(),
        state: "waiting".to_owned(),
        qr: Some(view),
        hint,
        poll_after_ms: 1500,
        expires_in_ms: qr.expires_in_seconds.saturating_mul(1000),
        app: login_app.as_str().to_owned(),
        app_label: login_app.label().to_owned(),
        apps: p115_apps(),
        account: None,
        credential: None,
    })
}

fn start_quark(cookie: &str, proxy: &str) -> CloudResult<StartView> {
    let options = QuarkOptions {
        proxy: proxy.trim().to_owned(),
        ..QuarkOptions::default()
    };
    let cookie = cookie.trim();
    if !cookie.is_empty() {
        let credential = quark::Credential::parse(cookie)?;
        let canonical = credential.cookie_header();
        let client = Quark::with_credential(credential, options)?;
        let account = client.check_login()?;
        let account = quark_account(account, String::new());
        let credential = quark_credential(canonical, &account)?;
        return Ok(StartView {
            session: String::new(),
            kind: "quark".to_owned(),
            state: "authorized".to_owned(),
            qr: None,
            hint: "已用粘贴的 Cookie 登录夸克。".to_owned(),
            poll_after_ms: 0,
            expires_in_ms: 0,
            app: String::new(),
            app_label: String::new(),
            apps: Vec::new(),
            account: Some(account),
            credential: Some(credential),
        });
    }

    let client = Quark::anonymous(options)?;
    let qr = client.start_qr()?;
    let view = qr_view(&qr.url).ok_or_else(|| {
        CloudError::new(CloudErrorKind::Internal, "二维码内容无法编码")
    })?;
    let session_id = format!("quark-{}", random_id()?);
    {
        let mut sessions = lock();
        prune_locked(&mut sessions);
        sessions.insert(
            session_id.clone(),
            SessionEntry {
                session: Session::Quark {
                    client,
                    id: qr.session.clone(),
                },
                created: Instant::now(),
            },
        );
    }
    Ok(StartView {
        session: session_id,
        kind: "quark".to_owned(),
        state: "waiting".to_owned(),
        qr: Some(view),
        hint: qr.hint,
        poll_after_ms: 1500,
        expires_in_ms: qr.expires_in_seconds.saturating_mul(1000),
        app: String::new(),
        app_label: String::new(),
        apps: Vec::new(),
        account: None,
        credential: None,
    })
}

fn status_view(state: &str, message: impl Into<String>, poll_after_ms: u64) -> PollView {
    PollView {
        state: state.to_owned(),
        message: message.into(),
        poll_after_ms,
        account: None,
        credential: None,
    }
}

/// 轮询一次。`authorized` 时带上凭据，并由调用方写入安全存储。
///
/// 会话取出后只在终态（authorized / expired / canceled / failed）真正释放；
/// 网络错误等可恢复失败会把会话放回注册表，下一次轮询接着用。
pub fn poll(session_id: &str) -> CloudResult<PollView> {
    let entry = {
        let mut sessions = lock();
        sessions.remove(session_id)
    };
    let Some(entry) = entry else {
        return Err(CloudError::new(
            CloudErrorKind::AuthExpired,
            "登录会话不存在或已过期，请重新获取二维码",
        ));
    };
    if entry.created.elapsed() >= SESSION_TTL {
        return Ok(status_view("expired", "二维码已过期，请重新获取", 0));
    }

    match entry.session {
        Session::P115 { client, qr } => poll_p115(session_id, client, qr),
        Session::Quark { client, id } => poll_quark(session_id, client, id),
    }
}

fn restore(session_id: &str, session: Session) {
    let mut sessions = lock();
    prune_locked(&mut sessions);
    sessions.insert(
        session_id.to_owned(),
        SessionEntry {
            session,
            created: Instant::now(),
        },
    );
}

fn poll_p115(
    session_id: &str,
    client: P115,
    qr: P115QrSession,
) -> CloudResult<PollView> {
    let state = match client.poll_qr(&qr.uid, qr.time, &qr.sign) {
        Ok(state) => state,
        // 瞬时网络错误：把会话放回去，下一次轮询还能继续。poll 开头已经
        // remove，不放回的话一次抖动就永久杀死会话，5 分钟的码必须重扫，
        // 界面上的「正在重试」分支也成了死逻辑。
        Err(error) => {
            restore(session_id, Session::P115 { client, qr });
            return Err(error);
        }
    };
    let poll_after = state.poll_after_ms.max(800);
    match state.status {
        P115QrStatus::Waiting => {
            restore(session_id, Session::P115 { client, qr });
            Ok(status_view("waiting", state.message, poll_after))
        }
        P115QrStatus::Scanned => {
            restore(session_id, Session::P115 { client, qr });
            Ok(status_view("scanned", state.message, poll_after))
        }
        P115QrStatus::Confirmed => {
            let login = match client.exchange_qr(&qr.uid, qr.app) {
                Ok(login) => login,
                // 换 Cookie 失败（多半也是网络抖动）：二维码还没过期，
                // 放回会话让下一次轮询重试。
                Err(error) => {
                    restore(session_id, Session::P115 { client, qr });
                    return Err(error);
                }
            };
            let canonical = login.credential.cookie_header();
            let account = p115_account(login.account, String::new());
            let credential = p115_credential(canonical, &account, qr.app)?;
            Ok(PollView {
                state: "authorized".to_owned(),
                message: "115 登录成功".to_owned(),
                poll_after_ms: 0,
                account: Some(account),
                credential: Some(credential),
            })
        }
        P115QrStatus::Expired => Ok(status_view("expired", "二维码已过期，请重新获取", 0)),
        P115QrStatus::Canceled => Ok(status_view("canceled", "已在手机上取消登录", 0)),
    }
}

fn poll_quark(session_id: &str, client: Quark, id: String) -> CloudResult<PollView> {
    let state = match client.poll_qr(&id) {
        Ok(state) => state,
        // 同 poll_p115：错误路径放回会话，只有终态才真正释放。
        Err(error) => {
            restore(session_id, Session::Quark { client, id });
            return Err(error);
        }
    };
    let poll_after = state.poll_after_ms.max(800);
    match state.status {
        QuarkQrStatus::Waiting => {
            restore(session_id, Session::Quark { client, id });
            Ok(status_view("waiting", state.message, poll_after))
        }
        QuarkQrStatus::Scanned => {
            restore(session_id, Session::Quark { client, id });
            Ok(status_view("scanned", state.message, poll_after))
        }
        QuarkQrStatus::Confirmed => {
            let login = match client.exchange_qr(&id) {
                Ok(login) => login,
                Err(error) => {
                    restore(session_id, Session::Quark { client, id });
                    return Err(error);
                }
            };
            let canonical = login.credential.cookie_header();
            let account = quark_account(login.account, String::new());
            let credential = quark_credential(canonical, &account)?;
            Ok(PollView {
                state: "authorized".to_owned(),
                message: "夸克登录成功".to_owned(),
                poll_after_ms: 0,
                account: Some(account),
                credential: Some(credential),
            })
        }
        QuarkQrStatus::Expired => Ok(status_view("expired", "二维码已过期，请重新获取", 0)),
        QuarkQrStatus::Canceled => Ok(status_view("canceled", "已在手机上取消登录", 0)),
        QuarkQrStatus::Failed => Ok(status_view(
            "failed",
            if state.message.is_empty() {
                "登录失败，请重新获取二维码".to_owned()
            } else {
                state.message
            },
            0,
        )),
    }
}

/// 取消并清理会话。幂等。
pub fn cancel(session_id: &str) {
    let mut sessions = lock();
    sessions.remove(session_id);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn qr_view_is_square_and_binary() {
        let view = qr_view("https://example.com/scan/abc").expect("二维码可编码");
        assert!(view.size > 10);
        assert_eq!(view.rows.len(), view.size as usize);
        for row in &view.rows {
            assert_eq!(row.len(), view.size as usize);
            assert!(row.chars().all(|c| c == '0' || c == '1'));
        }
    }

    #[test]
    fn unknown_kind_is_rejected_before_network() {
        let error = start("dropbox", "", "", "").unwrap_err();
        assert_eq!(error.code(), "INVALID_ARGUMENT");
    }

    #[test]
    fn polling_missing_session_is_not_a_crash() {
        let error = poll("cloud-missing").unwrap_err();
        assert_eq!(error.code(), "AUTH_EXPIRED");
        cancel("cloud-missing");
    }

    fn qr_session() -> P115QrSession {
        P115QrSession {
            uid: "42".to_owned(),
            time: 1_765_000_000,
            sign: "SG".to_owned(),
            url: "https://115.com/scan/dg-42".to_owned(),
            app: LoginApp::AlipayMini,
            app_label: LoginApp::AlipayMini.label().to_owned(),
            expires_in_seconds: 300,
        }
    }

    /// M-1 回归：poll 开头先把会话取出，网络错误必须放回。
    /// 否则一次抖动就永久杀死会话，5 分钟的码必须重扫，
    /// 界面上的「正在重试」分支也成了死逻辑。
    #[test]
    fn poll_error_restores_session_and_later_poll_succeeds() {
        use crate::cloud::p115::tests::test_options;
        use crate::cloud::test_http::{MockServer, Reply};

        // 第一次轮询 500（瞬时故障），第二次网络恢复、返回 waiting。
        let server = MockServer::start(vec![
            Reply::text(500, "boom"),
            Reply::json(200, r#"{"state":1,"data":{"status":0}}"#),
        ]);
        // test_options 已把重试压到 1 次：一次错误恰好消耗一个响应。
        let client = P115::anonymous(test_options(server.base())).unwrap();
        let session_id = "p115-test-error-restore";
        cancel(session_id);
        restore(session_id, Session::P115 { client, qr: qr_session() });

        let error = poll(session_id).unwrap_err();
        assert!(!error.message().is_empty());
        assert!(
            lock().contains_key(session_id),
            "错误路径之后会话应当被 restore，仍可继续轮询"
        );

        let view = poll(session_id).unwrap();
        assert_eq!(view.state, "waiting");
        assert!(lock().contains_key(session_id));

        cancel(session_id);
        assert!(!lock().contains_key(session_id));
    }

    /// 终态（服务商侧过期）才真正释放会话。
    #[test]
    fn terminal_provider_status_drops_session() {
        use crate::cloud::p115::tests::test_options;
        use crate::cloud::test_http::{MockServer, Reply};

        let server =
            MockServer::start(vec![Reply::json(200, r#"{"state":1,"data":{"status":-1}}"#)]);
        let client = P115::anonymous(test_options(server.base())).unwrap();
        let session_id = "p115-test-terminal-drop";
        cancel(session_id);
        restore(session_id, Session::P115 { client, qr: qr_session() });

        let view = poll(session_id).unwrap();
        assert_eq!(view.state, "expired");
        assert!(!lock().contains_key(session_id), "终态会话应当被移除");
    }

    /// M-2 回归：StartView / PollView 的 Debug 不能输出 Cookie 明文。
    #[test]
    fn credential_never_appears_in_debug_output() {
        let start = StartView {
            session: "p115-test-debug".to_owned(),
            kind: "p115".to_owned(),
            state: "authorized".to_owned(),
            qr: None,
            hint: String::new(),
            poll_after_ms: 0,
            expires_in_ms: 0,
            app: String::new(),
            app_label: String::new(),
            apps: Vec::new(),
            account: None,
            credential: Some("UID=1; CID=2; SEID=TOP-SECRET-SEID".to_owned()),
        };
        let text = format!("{start:?}");
        assert!(!text.contains("TOP-SECRET-SEID"), "{text}");
        assert!(!text.contains("UID=1"), "{text}");
        assert!(text.contains("redacted"), "{text}");

        let poll = PollView {
            state: "authorized".to_owned(),
            message: String::new(),
            poll_after_ms: 0,
            account: None,
            credential: Some("UID=1; CID=2; SEID=TOP-SECRET-SEID".to_owned()),
        };
        let text = format!("{poll:?}");
        assert!(!text.contains("TOP-SECRET-SEID"), "{text}");
        assert!(text.contains("redacted"), "{text}");
    }
}
