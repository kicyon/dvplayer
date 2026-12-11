//! 115 登录：扫码会话、Cookie 解析、登录态校验。
//!
//! 扫码流程（Web/App 接口，非官方 Open API）：
//! 1. `GET https://qrcodeapi.115.com/api/1.0/web/1.0/token` 拿 `uid/time/sign/qrcode`；
//! 2. `GET .../api/1.0/web/1.0/status/?uid&time&sign` 轮询；
//!    状态 `0` 等待、`1` 已扫、`2` 已确认、`-1` 过期、`-2` 取消，
//!    并兼容 `90038/90039/90037/90040/90033/90034/90041`；
//! 3. 确认后 `POST https://passportapi.115.com/app/1.0/{app}/1.0/login/qrcode/`
//!    （表单 `app`、`account=uid`）换 Cookie，校验 `UID/CID/SEID`。
//!
//! 登录端默认值与理由见 [`super::LoginApp`]。
//!
//! Cookie 解析规则转写自用户自有项目 HashSkiff 的
//! `src/hashskiff/p115/client.py::parse_cookie_string`（只保留格式兼容事实，
//! 不复制其业务逻辑）。

use std::fmt;

use reqwest::header::HeaderValue;
use serde::Serialize;
use serde_json::{json, Value};
use zeroize::Zeroize;

use super::{
    auth_error, check_api_state, json_bool, json_i64, json_str, provider_changed,
    CloudError, CloudErrorKind, CloudResult, LoginApp, P115,
};
use super::super::json_scalar;

/// 二维码扫码会话。二维码图片由 UI 层根据 `url` 渲染；核心只给文本。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct QrSession {
    pub uid: String,
    /// 115 的会话时间戳（秒），轮询时要原样带回。
    pub time: i64,
    pub sign: String,
    /// 二维码内容（通常是一个 `https://115.com/scan/...` 链接）。
    pub url: String,
    pub app: LoginApp,
    pub app_label: String,
    /// 客户端侧会话有效期建议：5 分钟。二维码自身过期以轮询状态为准。
    pub expires_in_seconds: u64,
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
    pub is_vip: bool,
}

/// 扫码换 Cookie 的完整结果：凭据 + 账号展示信息 + 登录端。
#[derive(Debug)]
pub struct LoginSession {
    pub account: LoginAccount,
    pub credential: Credential,
    pub app: LoginApp,
}

impl LoginSession {
    pub(crate) fn to_json(&self) -> Value {
        json!({
            "cookie": self.credential.cookie_header(),
            "fields": self.credential.field_count(),
            "user_id": self.account.user_id,
            "user_name": self.account.user_name,
            "is_vip": self.account.is_vip,
            "app": self.app.as_str(),
            "app_label": self.app.label(),
        })
    }
}

/// 115 凭据（Cookie）。
///
/// - 值在 Drop 时清零；
/// - `Debug` 只输出字段数，绝不打印值；
/// - 不实现 `Clone`，避免凭据在内存里无声扩散。
pub struct Credential {
    fields: Vec<(String, String)>,
}

impl Credential {
    /// 从任意受支持的粘贴格式解析：浏览器请求头、cURL、EditThisCookie JSON、
    /// DevTools 表格、Netscape cookies.txt、`k=v; k2=v2`。
    pub fn parse(raw: &str) -> CloudResult<Self> {
        let fields = parse_cookie_string(raw);
        if fields.is_empty() {
            return Err(CloudError::new(
                CloudErrorKind::InvalidInput,
                "没有识别到 115 Cookie，请粘贴 UID/CID/SEID 所在的整段 Cookie",
            ));
        }
        Self::from_fields(fields)
    }

    pub(crate) fn from_fields(fields: Vec<(String, String)>) -> CloudResult<Self> {
        let required = ["UID", "CID", "SEID"];
        let mut ordered: Vec<(String, String)> = Vec::with_capacity(fields.len());
        for name in ["UID", "CID", "SEID", "KID"] {
            if let Some((_, value)) = fields
                .iter()
                .find(|(key, _)| key.eq_ignore_ascii_case(name))
            {
                let value = value.trim();
                if !value.is_empty() {
                    ordered.push((name.to_owned(), value.to_owned()));
                }
            }
        }
        for (key, value) in fields {
            let key = key.trim().to_owned();
            if key.is_empty()
                || ["UID", "CID", "SEID", "KID"]
                    .iter()
                    .any(|name| key.eq_ignore_ascii_case(name))
            {
                continue;
            }
            ordered.push((key, value.trim().to_owned()));
        }
        let missing: Vec<&str> = required
            .iter()
            .copied()
            .filter(|name| {
                !ordered
                    .iter()
                    .any(|(key, _)| key.eq_ignore_ascii_case(name))
            })
            .collect();
        if !missing.is_empty() {
            return Err(CloudError::new(
                CloudErrorKind::InvalidInput,
                format!("115 Cookie 缺少字段：{}", missing.join("、")),
            ));
        }
        Ok(Self { fields: ordered })
    }

    pub(crate) fn from_cookie_value(value: &Value) -> CloudResult<Self> {
        match value {
            Value::String(text) => Self::from_fields(parse_cookie_string(text)),
            Value::Object(map) => {
                let fields = map
                    .iter()
                    .filter_map(|(key, value)| {
                        json_scalar(Some(value)).map(|text| (key.clone(), text))
                    })
                    .collect();
                Self::from_fields(fields)
            }
            _ => Err(CloudError::new(
                CloudErrorKind::InvalidResponse,
                "115 登录结果里的 cookie 既不是字符串也不是对象",
            )),
        }
    }

    /// 生成 `Cookie` 请求头的值。只在发请求时调用，不要写日志。
    pub fn cookie_header(&self) -> String {
        self.fields
            .iter()
            .map(|(key, value)| format!("{key}={value}"))
            .collect::<Vec<_>>()
            .join("; ")
    }

    pub fn field_count(&self) -> usize {
        self.fields.len()
    }

    /// Cookie 里的账号 uid（`UID` 值在第一个 `_` 之前的部分）。
    pub fn user_id(&self) -> Option<&str> {
        self.fields
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case("UID"))
            .map(|(_, value)| value.split('_').next().unwrap_or(value))
            .filter(|value| !value.is_empty())
    }

    pub(crate) fn header_value(&self) -> CloudResult<HeaderValue> {
        let mut value = HeaderValue::from_str(&self.cookie_header()).map_err(|_| {
            CloudError::new(
                CloudErrorKind::InvalidInput,
                "115 Cookie 含非法头部字符",
            )
        })?;
        value.set_sensitive(true);
        Ok(value)
    }
}

impl fmt::Debug for Credential {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Credential")
            .field("fields", &self.fields.len())
            .field("redacted", &true)
            .finish()
    }
}

impl Drop for Credential {
    fn drop(&mut self) {
        for (_, value) in &mut self.fields {
            value.zeroize();
        }
    }
}

/// 解析多种 Cookie 粘贴格式，返回保持出现顺序的键值对。
///
/// 非法键（`Path`、`Domain`、`Expires`、`HttpOnly`、数字键等）会被过滤；
/// 同名键后出现的值覆盖先出现的值，但保留第一次出现的位置（与 Python dict 一致）。
pub fn parse_cookie_string(raw: &str) -> Vec<(String, String)> {
    let text = raw.trim();
    let mut fields: Vec<(String, String)> = Vec::new();
    if text.is_empty() {
        return fields;
    }

    if text.starts_with('[') || text.starts_with('{') {
        if let Ok(value) = serde_json::from_str::<Value>(text) {
            let items: Vec<&Value> = match &value {
                Value::Array(items) => items.iter().collect(),
                Value::Object(map) => match map.get("cookies").or_else(|| map.get("data")) {
                    Some(Value::Array(items)) => items.iter().collect(),
                    _ => vec![&value],
                },
                _ => Vec::new(),
            };
            let mut parsed = Vec::new();
            for item in items {
                let Some(object) = item.as_object() else {
                    continue;
                };
                let name = object
                    .get("name")
                    .or_else(|| object.get("key"))
                    .and_then(|value| json_scalar(Some(value)));
                let Some(name) = name else {
                    continue;
                };
                let Some(value) = object.get("value").and_then(|value| json_scalar(Some(value)))
                else {
                    continue;
                };
                let domain = object
                    .get("domain")
                    .or_else(|| object.get("host"))
                    .and_then(|value| json_str(Some(value)))
                    .unwrap_or("");
                if !domain.is_empty() && !domain.contains("115") && !domain.contains("anxia") {
                    continue;
                }
                push_pair(&mut parsed, &name, &value);
            }
            if !parsed.is_empty() {
                return parsed;
            }
        }
    }

    for line in text.lines() {
        let mut line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut lower = line.to_ascii_lowercase();
        for prefix in [
            "-h ",
            "-h'",
            "cookie:",
            "set-cookie:",
            "\"cookie:",
            "'cookie:",
        ] {
            if lower.starts_with(prefix) {
                line = line[prefix.len()..].trim();
                lower = line.to_ascii_lowercase();
                break;
            }
        }
        let line_owned = line
            .trim_matches('"')
            .trim_matches('\'')
            .trim()
            .to_owned();
        let line = line_owned.as_str();
        if line.to_ascii_lowercase().starts_with("cookie:") {
            line_strip_prefix(&mut fields, line[7..].trim());
            continue;
        }
        if line.contains('\t') {
            let parts: Vec<&str> = line.split('\t').map(str::trim).collect();
            if parts.len() >= 2
                && parts[0].eq_ignore_ascii_case("name")
                && parts[1].eq_ignore_ascii_case("value")
            {
                continue;
            }
            // Netscape 的第一列是域名（以 . 开头），名字在第 6 列；
            // Chrome DevTools 的表格是 Name / Value / Domain...，名字在前两列。
            if parts.len() >= 7 && parts[0].starts_with('.') {
                push_pair(&mut fields, parts[5], parts[6]);
            } else if parts.len() >= 2 && !parts[1].is_empty() {
                if !fields.iter().any(|(key, _)| key == parts[0]) {
                    push_pair(&mut fields, parts[0], parts[1]);
                }
            }
            continue;
        }
        if line.contains(';') {
            for segment in line.split(';') {
                if let Some((key, value)) = segment.trim().split_once('=') {
                    push_pair(&mut fields, key, value);
                }
            }
            continue;
        }
        if let Some((key, value)) = line.split_once('=') {
            push_pair(&mut fields, key, value);
        }
    }

    fields.retain(|(key, _)| !bad_key(key));
    fields
}

fn line_strip_prefix(fields: &mut Vec<(String, String)>, line: &str) {
    for segment in line.split(';') {
        if let Some((key, value)) = segment.trim().split_once('=') {
            push_pair(fields, key, value);
        }
    }
}

fn push_pair(fields: &mut Vec<(String, String)>, key: &str, value: &str) {
    let key = key.trim();
    let value = value.trim().trim_matches('"');
    if key.is_empty() {
        return;
    }
    if let Some((_, existing)) = fields.iter_mut().find(|(name, _)| name == key) {
        *existing = value.to_owned();
        return;
    }
    fields.push((key.to_owned(), value.to_owned()));
}

fn bad_key(key: &str) -> bool {
    let lower = key.to_ascii_lowercase();
    if key.is_empty() {
        return true;
    }
    if [" ", "expires", "httponly", "path", "domain", "samesite"]
        .iter()
        .any(|token| lower.contains(token))
    {
        return true;
    }
    key.chars().all(|ch| ch.is_ascii_digit()) || key.contains('.')
}

impl P115 {
    /// 创建扫码会话。返回二维码内容 URL 与会话键，UI 自己渲染二维码。
    pub fn start_qr(&self, app: LoginApp) -> CloudResult<QrSession> {
        let url = format!(
            "{}/api/1.0/web/1.0/token",
            self.http.options.endpoints.qrcode
        );
        let value = self.get_json(&url, &[], false, false)?;
        if json_bool(value.get("state")) == Some(false) {
            check_api_state(&value)?;
            return Err(provider_changed("115 未返回二维码会话"));
        }
        let data = value
            .get("data")
            .and_then(Value::as_object)
            .ok_or_else(|| provider_changed("115 二维码响应缺少 data"))?;
        let uid = data
            .get("uid")
            .and_then(|value| json_scalar(Some(value)))
            .filter(|value| !value.is_empty())
            .ok_or_else(|| provider_changed("115 二维码响应缺少 uid"))?;
        let time = json_i64(data.get("time"))
            .ok_or_else(|| provider_changed("115 二维码响应缺少 time"))?;
        let sign = json_str(data.get("sign"))
            .filter(|value| !value.is_empty())
            .ok_or_else(|| provider_changed("115 二维码响应缺少 sign"))?
            .to_owned();
        let fallback = format!("https://115.com/scan/dg-{uid}");
        // 二维码内容走 `trusted_115_url` 的 host 后缀白名单：子串匹配
        // `contains("115")` 会放行 `115.evil.test` 这类仿冒域名，而二维码
        // 是给用户直接扫的，不能信。被拒时回退固定扫码地址，与缺省
        // `qrcode` 字段时的行为一致。
        let qr_url = json_str(data.get("qrcode"))
            .filter(|value| super::trusted_115_url(value).is_ok())
            .map(str::to_owned)
            .unwrap_or(fallback);
        Ok(QrSession {
            uid,
            time,
            sign,
            url: qr_url,
            app,
            app_label: app.label().to_owned(),
            expires_in_seconds: 300,
        })
    }

    /// 轮询扫码状态。网络/解析失败返回错误，二维码过期返回
    /// [`QrStatus::Expired`]（不是错误）。
    pub fn poll_qr(&self, uid: &str, time: i64, sign: &str) -> CloudResult<QrState> {
        if uid.trim().is_empty() || sign.trim().is_empty() {
            return Err(CloudError::invalid_input("uid/sign"));
        }
        let base = &self.http.options.endpoints.qrcode;
        let query = [
            ("uid", uid.to_owned()),
            ("time", time.to_string()),
            ("sign", sign.to_owned()),
        ];
        let primary = format!("{base}/api/1.0/web/1.0/status/");
        let value = match self.get_json(&primary, &query, false, false) {
            Ok(value) => value,
            Err(error) if matches!(error.status(), Some(404 | 405)) => {
                // 115 同时存在 /get/status/ 与 /api/1.0/web/1.0/status/ 两套路径，
                // 社区实现各用一套；主路径失效时自动回退。
                self.get_json(&format!("{base}/get/status/"), &query, false, false)?
            }
            Err(error) => return Err(error),
        };
        Ok(map_status(&value))
    }

    /// 二维码确认后换 Cookie。只能在 `qr_poll` 返回 Confirmed 后调用。
    pub fn exchange_qr(&self, uid: &str, app: LoginApp) -> CloudResult<LoginSession> {
        let account = uid.trim();
        if account.is_empty() {
            return Err(CloudError::invalid_input("uid"));
        }
        let url = format!(
            "{}/app/1.0/{}/1.0/login/qrcode/",
            self.http.options.endpoints.passport,
            app.as_str()
        );
        let value = self.post_form_json(
            &url,
            &[
                ("app", app.as_str().to_owned()),
                ("account", account.to_owned()),
            ],
            false,
            true,
        )?;
        let data = value
            .get("data")
            .and_then(Value::as_object)
            .ok_or_else(|| provider_changed("115 登录结果缺少 data"))?;
        let cookie = data
            .get("cookie")
            .ok_or_else(|| provider_changed("115 登录结果缺少 cookie"))?;
        let credential = Credential::from_cookie_value(cookie)?;
        let account = LoginAccount {
            user_id: data
                .get("user_id")
                .and_then(|value| json_scalar(Some(value)))
                .unwrap_or_default(),
            user_name: data
                .get("user_name")
                .or_else(|| data.get("name"))
                .and_then(|value| json_str(Some(value)))
                .unwrap_or_default()
                .to_owned(),
            is_vip: json_bool(data.get("is_vip").or_else(|| data.get("vip"))).unwrap_or(false),
        };
        Ok(LoginSession {
            account,
            credential,
            app,
        })
    }

    /// 登录态校验。先试 `webapi.115.com/user/info`，失败再退回
    /// `my.115.com/?ct=guide&ac=status`。这两个都不踢其它设备。
    pub fn check_login(&self) -> CloudResult<LoginAccount> {
        let endpoints = &self.http.options.endpoints;
        match self.get_json(&format!("{}/user/info", endpoints.webapi), &[], true, true) {
            Ok(value) => {
                let fallback_id = self
                    .credential
                    .as_ref()
                    .and_then(Credential::user_id)
                    .unwrap_or_default();
                return account_from_user_info(&value, fallback_id);
            }
            Err(error)
                if matches!(
                    error.kind(),
                    CloudErrorKind::AuthExpired
                        | CloudErrorKind::RateLimited
                        | CloudErrorKind::RiskControl
                        | CloudErrorKind::Timeout
                        | CloudErrorKind::TooLarge
                ) =>
            {
                return Err(error);
            }
            Err(_) => {}
        }

        let value = self.get_json(
            &format!("{}/?ct=guide&ac=status", endpoints.my),
            &[],
            true,
            false,
        )?;
        if json_bool(value.get("state")) != Some(true) {
            return Err(auth_error(0, ""));
        }
        let user_id = self
            .credential
            .as_ref()
            .and_then(Credential::user_id)
            .unwrap_or_default()
            .to_owned();
        Ok(LoginAccount {
            user_name: user_id.clone(),
            user_id,
            is_vip: false,
        })
    }
}

/// 便捷函数：用一段粘贴的 Cookie 校验登录态。
pub fn check_login_cookie(raw: &str, options: super::P115Options) -> CloudResult<LoginAccount> {
    let credential = Credential::parse(raw)?;
    P115::with_credential(credential, options)?.check_login()
}

/// `user/info` 的 `data` 有两种实测形态：
/// - 对象或单元素数组：`{user_id, user_name, is_vip}`（网页端旧形态）；
/// - 字符串：脱敏手机号（如 `182*****912`，tv/app 登录端），此时 uid 只
///   能从 Cookie 的 `UID` 取。
fn account_from_user_info(value: &Value, fallback_id: &str) -> CloudResult<LoginAccount> {
    let data = value.get("data");
    if let Some(Value::String(text)) = data {
        let name = text.trim();
        if !name.is_empty() {
            return Ok(LoginAccount {
                user_id: fallback_id.to_owned(),
                user_name: name.to_owned(),
                is_vip: false,
            });
        }
    }
    let object = match data {
        Some(Value::Array(items)) => items.first().and_then(Value::as_object),
        Some(Value::Object(map)) => Some(map),
        _ => None,
    };
    let map = object.ok_or_else(|| {
        CloudError::new(
            CloudErrorKind::InvalidResponse,
            "115 用户信息缺少 data",
        )
    })?;
    let user_id = ["user_id", "uid"]
        .iter()
        .find_map(|key| map.get(*key).and_then(|value| json_scalar(Some(value))))
        .unwrap_or_default();
    let user_id = if user_id.is_empty() {
        fallback_id.to_owned()
    } else {
        user_id
    };
    let user_name = ["user_name", "name", "nickname"]
        .iter()
        .find_map(|key| map.get(*key).and_then(|value| json_str(Some(value))))
        .filter(|value| !value.is_empty())
        .unwrap_or(&user_id)
        .to_owned();
    if user_id.is_empty() && user_name.is_empty() {
        return Err(CloudError::new(
            CloudErrorKind::InvalidResponse,
            "115 用户信息缺少账号字段",
        ));
    }
    Ok(LoginAccount {
        user_id,
        user_name,
        is_vip: json_bool(map.get("is_vip").or_else(|| map.get("vip"))).unwrap_or(false),
    })
}

fn map_status(value: &Value) -> QrState {
    let data = value.get("data");
    let numeric = data.and_then(|data| json_i64(data.get("status")));
    let code = json_i64(value.get("code"));
    let state_true = matches!(value.get("state"), Some(Value::Bool(true)));
    let message = data
        .and_then(|data| json_str(data.get("msg")).or_else(|| json_str(data.get("message"))))
        .or_else(|| json_str(value.get("message")))
        .unwrap_or("");

    let (status, fallback) = if state_true || numeric == Some(2) || code == Some(90040) {
        (QrStatus::Confirmed, "手机已确认，正在换 Cookie")
    } else if numeric == Some(1) || matches!(code, Some(90039 | 90037)) {
        (QrStatus::Scanned, "已扫码，请在手机 115 App 点击确认")
    } else if numeric == Some(-1) || matches!(code, Some(90033 | 90034)) {
        (QrStatus::Expired, "二维码已过期，请刷新")
    } else if numeric == Some(-2) || code == Some(90041) {
        (QrStatus::Canceled, "已在手机端取消登录")
    } else {
        (QrStatus::Waiting, "等待手机 115 App 扫描二维码")
    };
    QrState {
        status,
        message: if message.is_empty() {
            fallback.to_owned()
        } else {
            message.chars().take(120).collect()
        },
        poll_after_ms: 1500,
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use super::*;
    use crate::cloud::p115::tests::test_options;
    use crate::cloud::test_http::{MockServer, Reply};

    fn credential() -> Credential {
        Credential::parse("UID=1_a; CID=2; SEID=secret-seid; KID=4").unwrap()
    }

    #[test]
    fn parses_plain_pairs_and_last_value_wins() {
        let fields = parse_cookie_string("UID=1; CID=2; UID=9; SEID=3");
        assert_eq!(fields.len(), 3);
        assert_eq!(fields[0], ("UID".into(), "9".into()));
        assert_eq!(fields[2], ("SEID".into(), "3".into()));
    }

    #[test]
    fn parses_browser_cookie_header_and_quotes() {
        let fields = parse_cookie_string("Cookie: UID=1; CID=2; SEID=3");
        assert_eq!(fields.len(), 3);
        let fields = parse_cookie_string("\"Cookie: UID=1; CID=2\"");
        assert_eq!(fields[0].0, "UID");
    }

    #[test]
    fn parses_curl_headers_on_their_own_lines() {
        let raw = "curl 'https://115.com/' \\\n  -H 'cookie: UID=1; CID=2; SEID=3' \\\n  -H 'accept: */*'";
        let fields = parse_cookie_string(raw);
        let keys: Vec<&str> = fields.iter().map(|(key, _)| key.as_str()).collect();
        assert_eq!(keys, ["UID", "CID", "SEID"]);
    }

    #[test]
    fn parses_edit_this_cookie_json_and_filters_other_domains() {
        let raw = r#"[
            {"domain":".115.com","name":"UID","value":"1"},
            {"domain":".115.com","name":"SEID","value":"3"},
            {"domain":".baidu.com","name":"BDUSS","value":"x"}
        ]"#;
        let fields = parse_cookie_string(raw);
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[0].0, "UID");
        let wrapped = r#"{"cookies":[{"name":"CID","value":"2"}]}"#;
        assert_eq!(parse_cookie_string(wrapped)[0], ("CID".into(), "2".into()));
    }

    #[test]
    fn parses_devtools_table_and_netscape() {
        let table = "# Netscape HTTP Cookie File\n.115.com\tTRUE\t/\tTRUE\t0\tUID\t1\n.115.com\tTRUE\t/\tTRUE\t0\tSEID\t3";
        let fields = parse_cookie_string(table);
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[1], ("SEID".into(), "3".into()));
        let devtools = "Name\tValue\tDomain\tPath\tExpires\tSize\tHttpOnly\nUID\t1\t.115.com\t/\t0\t1\ttrue";
        let fields = parse_cookie_string(devtools);
        assert_eq!(fields.len(), 1);
        assert_eq!(fields[0], ("UID".into(), "1".into()));
    }

    #[test]
    fn filters_cookie_attributes_and_junk_keys() {
        let fields = parse_cookie_string(
            "Path=/; Domain=.115.com; Expires=Wed; HttpOnly; SameSite=Lax; 123=4; a.b=5; UID=1",
        );
        assert_eq!(fields, vec![("UID".to_owned(), "1".to_owned())]);
        assert!(parse_cookie_string("   ").is_empty());
    }

    #[test]
    fn credential_requires_uid_cid_seid() {
        assert!(Credential::parse("UID=1; CID=2; SEID=3").is_ok());
        let error = Credential::parse("UID=1; CID=2").err().unwrap();
        assert_eq!(error.kind(), CloudErrorKind::InvalidInput);
        assert!(error.message().contains("SEID"));
        assert!(Credential::parse("").is_err());
    }

    #[test]
    fn credential_debug_and_errors_never_print_values() {
        let credential = Credential::parse("UID=1; CID=2; SEID=TOP-SECRET-SEID").unwrap();
        let text = format!("{credential:?}");
        assert!(!text.contains("TOP-SECRET-SEID"));
        assert!(text.contains("redacted"));
        assert_eq!(credential.field_count(), 3);
        assert_eq!(credential.user_id(), Some("1"));
        let header = credential.cookie_header();
        assert!(header.starts_with("UID=1; CID=2; SEID="));
        let _ = credential.header_value().unwrap();
    }

    #[test]
    fn cookie_object_from_qr_login_is_normalized() {
        let value = json!({"SEID":"3","UID":"1","CID":"2","KID":"4","extra":"x"});
        let credential = Credential::from_cookie_value(&value).unwrap();
        assert_eq!(
            credential.cookie_header(),
            "UID=1; CID=2; SEID=3; KID=4; extra=x"
        );
    }

    fn options(server: &MockServer) -> super::super::P115Options {
        test_options(server.base())
    }

    #[test]
    fn qr_start_returns_url_and_session_keys() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":1,"data":{"uid":"12345","time":1765000000,"sign":"SG","qrcode":"https://115.com/scan/dg-12345"}}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        let session = client.start_qr(LoginApp::Tv).unwrap();
        assert_eq!(session.uid, "12345");
        assert_eq!(session.time, 1765000000);
        assert_eq!(session.sign, "SG");
        assert_eq!(session.url, "https://115.com/scan/dg-12345");
        assert_eq!(session.app, LoginApp::Tv);
        assert_eq!(session.app_label, "115 电视端");
        assert_eq!(session.expires_in_seconds, 300);
        let request = &server.requests()[0];
        assert_eq!(request.path, "/api/1.0/web/1.0/token");
        assert!(request.headers["user-agent"].contains("115Browser"));
        assert_eq!(request.headers["referer"], "https://115.com/");
    }

    #[test]
    fn qr_start_falls_back_to_scan_url_and_rejects_missing_fields() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":1,"data":{"uid":777,"time":"1765000000","sign":"SG"}}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        let session = client.start_qr(LoginApp::AlipayMini).unwrap();
        assert_eq!(session.uid, "777");
        assert_eq!(session.url, "https://115.com/scan/dg-777");
        assert!(session.time == 1765000000);

        let server = MockServer::start(vec![Reply::json(200, r#"{"state":1,"data":{}}"#)]);
        let client = P115::anonymous(options(&server)).unwrap();
        assert_eq!(
            client.start_qr(LoginApp::AlipayMini).unwrap_err().code(),
            "PROVIDER_CHANGED"
        );
    }

    #[test]
    fn qr_start_rejects_untrusted_qrcode_hosts() {
        // 二维码内容 URL 由 UI 直接渲染给用户扫，必须过 `trusted_115_url` 的
        // host 后缀白名单；仿冒域名与非 https 一律拒绝，回退固定扫码地址。
        // 旧实现是子串匹配 `contains("115")`，`115.evil.test` 这类域名能过。
        let rejected = [
            "https://115.evil.test/scan",
            "https://115.com.evil.test/scan",
            "https://evil115.com/scan",
            "http://115.com/scan/insecure",
        ];
        for qrcode in rejected {
            let body = format!(
                r#"{{"state":1,"data":{{"uid":"42","time":1,"sign":"S","qrcode":"{qrcode}"}}}}"#
            );
            let server = MockServer::start(vec![Reply::json(200, &body)]);
            let client = P115::anonymous(options(&server)).unwrap();
            let session = client.start_qr(LoginApp::Tv).unwrap();
            assert_eq!(session.url, "https://115.com/scan/dg-42", "{qrcode}");
        }
        // 合法域名（含 115cdn 子域）原样通过。
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":1,"data":{"uid":"42","time":1,"sign":"S","qrcode":"https://qr.115cdn.com/scan"}}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        assert_eq!(
            client.start_qr(LoginApp::Tv).unwrap().url,
            "https://qr.115cdn.com/scan"
        );
    }

    #[test]
    fn qr_poll_maps_every_status_and_compat_code() {
        let cases = [
            (r#"{"state":1,"data":{"status":0}}"#, QrStatus::Waiting),
            (r#"{"state":1,"code":90038}"#, QrStatus::Waiting),
            (r#"{"state":1,"data":{"status":1}}"#, QrStatus::Scanned),
            (r#"{"state":1,"code":90039}"#, QrStatus::Scanned),
            (r#"{"state":1,"code":90037}"#, QrStatus::Scanned),
            (r#"{"state":1,"data":{"status":2}}"#, QrStatus::Confirmed),
            (r#"{"state":1,"code":90040}"#, QrStatus::Confirmed),
            (r#"{"state":true,"data":{}}"#, QrStatus::Confirmed),
            (r#"{"state":1,"data":{"status":-1}}"#, QrStatus::Expired),
            (r#"{"state":1,"code":90033}"#, QrStatus::Expired),
            (r#"{"state":1,"code":90034}"#, QrStatus::Expired),
            (r#"{"state":1,"data":{"status":-2}}"#, QrStatus::Canceled),
            (r#"{"state":1,"code":90041}"#, QrStatus::Canceled),
            (r#"{"state":1,"data":{"status":9}}"#, QrStatus::Waiting),
        ];
        for (body, expected) in cases {
            let server = MockServer::start(vec![Reply::json(200, body)]);
            let client = P115::anonymous(options(&server)).unwrap();
            let state = client.poll_qr("123", 100, "SG").unwrap();
            assert_eq!(state.status, expected, "{body}");
            assert!(!state.message.is_empty());
            assert_eq!(state.poll_after_ms, 1500);
            assert_eq!(
                server.requests()[0].path,
                "/api/1.0/web/1.0/status/?uid=123&time=100&sign=SG"
            );
        }
    }

    #[test]
    fn qr_poll_falls_back_to_legacy_status_path() {
        let server = MockServer::start(vec![
            Reply::text(404, "not found"),
            Reply::json(200, r#"{"state":1,"data":{"status":2}}"#),
        ]);
        let client = P115::anonymous(options(&server)).unwrap();
        assert_eq!(client.poll_qr("1", 2, "S").unwrap().status, QrStatus::Confirmed);
        let paths: Vec<String> = server
            .requests()
            .into_iter()
            .map(|request| request.path)
            .collect();
        assert_eq!(paths[0], "/api/1.0/web/1.0/status/?uid=1&time=2&sign=S");
        assert_eq!(paths[1], "/get/status/?uid=1&time=2&sign=S");
    }

    #[test]
    fn exchange_uses_selected_app_path_and_returns_credential() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":1,"data":{"cookie":{"UID":"1","CID":"2","SEID":"3","KID":"4"},"user_id":42,"user_name":"kiwi","is_vip":1}}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        let session = client.exchange_qr("900", LoginApp::Tv).unwrap();
        assert_eq!(session.app, LoginApp::Tv);
        assert_eq!(session.account.user_id, "42");
        assert_eq!(session.account.user_name, "kiwi");
        assert!(session.account.is_vip);
        assert_eq!(
            session.credential.cookie_header(),
            "UID=1; CID=2; SEID=3; KID=4"
        );
        let request = &server.requests()[0];
        assert_eq!(request.method, "POST");
        assert_eq!(request.path, "/app/1.0/tv/1.0/login/qrcode/");
        assert!(request.body.contains("app=tv"));
        assert!(request.body.contains("account=900"));
    }

    #[test]
    fn exchange_uses_each_login_app_path() {
        for app in LoginApp::ALL {
            let server = MockServer::start(vec![Reply::json(
                200,
                r#"{"state":1,"data":{"cookie":{"UID":"1","CID":"2","SEID":"3"}}}"#,
            )]);
            let client = P115::anonymous(options(&server)).unwrap();
            assert!(client.exchange_qr("9", app).is_ok());
            assert_eq!(
                server.requests()[0].path,
                format!("/app/1.0/{}/1.0/login/qrcode/", app.as_str())
            );
        }
    }

    #[test]
    fn errors_never_echo_cookie_material() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":false,"code":99,"error":"bad UID=1; SEID=TOP-SECRET-SEID"}"#,
        )]);
        let client = P115::with_credential(credential(), options(&server)).unwrap();
        let error = client.check_login().unwrap_err();
        assert_eq!(error.code(), "AUTH_EXPIRED");
        assert!(!error.message().contains("TOP-SECRET-SEID"));
        assert!(!error.message().contains("UID=1"));
    }

    #[test]
    fn exchange_accepts_cookie_string_and_rejects_missing_fields() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":1,"data":{"cookie":"UID=1; CID=2; SEID=3"}}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        assert!(client.exchange_qr("1", LoginApp::Web).is_ok());

        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":1,"data":{"cookie":{"UID":"1","CID":"2"}}}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        let error = client.exchange_qr("1", LoginApp::Web).unwrap_err();
        assert_eq!(error.code(), "INVALID_ARGUMENT");
        assert!(error.message().contains("SEID"));
    }

    #[test]
    fn check_login_reads_user_info_object_and_array() {
        for body in [
            r#"{"state":true,"data":{"user_id":7,"user_name":"kiwi","is_vip":true}}"#,
            r#"{"state":true,"data":[{"user_id":"7","user_name":"kiwi","vip":1}]}"#,
        ] {
            let server = MockServer::start(vec![Reply::json(200, body)]);
            let client = P115::with_credential(credential(), options(&server)).unwrap();
            let account = client.check_login().unwrap();
            assert_eq!(account.user_id, "7");
            assert_eq!(account.user_name, "kiwi");
            assert!(account.is_vip);
            assert_eq!(server.requests()[0].path, "/user/info");
        }
    }

    #[test]
    fn check_login_accepts_masked_phone_data() {
        // tv/app 登录端的 user/info 只回脱敏手机号字符串，不是对象。
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":true,"data":"182*****912"}"#,
        )]);
        let client = P115::with_credential(credential(), options(&server)).unwrap();
        let account = client.check_login().unwrap();
        assert_eq!(account.user_name, "182*****912");
        assert_eq!(account.user_id, "1");
        assert!(!account.is_vip);
        assert_eq!(server.requests().len(), 1);
    }

    #[test]
    fn check_login_falls_back_to_guide_status() {
        let server = MockServer::start(vec![
            Reply::text(500, "down"),
            Reply::json(200, r#"{"state":true}"#),
        ]);
        let mut options = options(&server);
        options.retry.max_attempts = 1;
        let client = P115::with_credential(credential(), options).unwrap();
        let account = client.check_login().unwrap();
        assert_eq!(account.user_id, "1");
        assert_eq!(account.user_name, "1");
        assert!(account.user_id.is_empty() == false);
        assert_eq!(server.requests()[1].path, "/?ct=guide&ac=status");
    }

    #[test]
    fn check_login_reports_auth_expiry() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":false,"code":99,"error":"登录已失效"}"#,
        )]);
        let client = P115::with_credential(credential(), options(&server)).unwrap();
        assert_eq!(client.check_login().unwrap_err().code(), "AUTH_EXPIRED");

        let server = MockServer::start(vec![
            Reply::json(200, r#"{"state":false}"#),
            Reply::json(200, r#"{"state":false}"#),
        ]);
        let client = P115::with_credential(credential(), options(&server)).unwrap();
        assert_eq!(client.check_login().unwrap_err().code(), "AUTH_EXPIRED");
    }

    #[test]
    fn auth_requests_carry_cookie_but_login_requests_do_not() {
        let server = MockServer::start(vec![
            Reply::json(
                200,
                r#"{"state":true,"data":{"user_id":1,"user_name":"u"}}"#,
            ),
            Reply::json(
                200,
                r#"{"state":1,"data":{"uid":"1","time":1,"sign":"s"}}"#,
            ),
        ]);
        let client = P115::with_credential(credential(), options(&server)).unwrap();
        client.check_login().unwrap();
        client.start_qr(LoginApp::Tv).unwrap();
        let requests = server.requests();
        assert!(requests[0].headers.contains_key("cookie"));
        assert!(!requests[1].headers.contains_key("cookie"));
    }

    #[test]
    fn exchange_error_is_classified() {
        let server = MockServer::start(vec![Reply::json(
            200,
            r#"{"state":false,"code":40199002,"error":"二维码已过期"}"#,
        )]);
        let client = P115::anonymous(options(&server)).unwrap();
        assert_eq!(
            client.exchange_qr("1", LoginApp::Tv).unwrap_err().code(),
            "AUTH_EXPIRED"
        );
    }

    #[test]
    fn network_failure_surfaces_timeout() {
        let server = MockServer::start(vec![Reply::json(200, "{}").delayed(Duration::from_millis(300))]);
        let mut options = options(&server);
        options.timeout = Duration::from_millis(40);
        options.retry.max_attempts = 1;
        let client = P115::anonymous(options).unwrap();
        let error = client.start_qr(LoginApp::Tv).unwrap_err();
        assert_eq!(error.code(), "TIMEOUT");
    }
}
