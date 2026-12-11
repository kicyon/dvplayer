//! 夸克 Cookie：多格式解析、轮换合并、脱敏与导出。
//!
//! 夸克 PC 接口用完整浏览器会话 Cookie 鉴权：`__puus` 是主会话 Cookie
//! （约 3 小时有效，服务端会轮换），`__pus` 由部分流程下发，`ctoken` 等
//! 也要一起带上。只取 `__puus` 会在部分接口上缺字段（调研 §4.2）。
//!
//! 解析格式参考用户自有项目 HashSkiff 的 `parse_cookie_string` 思路与
//! MIT 的 rclone Quark 后端（`cookieStore`），只保留格式兼容事实。

use std::fmt;

use reqwest::header::{HeaderMap, SET_COOKIE};
use serde_json::{json, Value};
use zeroize::Zeroize;

use crate::cloud::{json_scalar, json_str, now_secs, CloudError, CloudErrorKind, CloudResult};

const AUTH_COOKIES: [&str; 3] = ["__pus", "__puus", "ctoken"];

/// 单个 Cookie 键或值的字节长度上限（评审 #11：此前键值长度无界）。
///
/// 口径：Cookie 键值最终以 HTTP 头发出，取仓内 iptv 自定义头值同款
/// 4096 字节上限（`iptv/mod.rs` 的 `custom_headers`），也与 RFC 6265
/// §6.1 的单 Cookie 4096 字节标准一致；该值远大于夸克真实会话值的量级
/// （id 类 512/128 字节口径对不透明会话值过紧，不采用），合法 Cookie
/// 不会误伤。超限条目按非法键同样的既有口径跳过；全部被跳过时由
/// [`Credential::parse`] 的既有校验失败兜底，不新造错误类型。
const MAX_COOKIE_FIELD_BYTES: usize = 4096;

fn field_within_limit(key: &str, value: &str) -> bool {
    key.len() <= MAX_COOKIE_FIELD_BYTES && value.len() <= MAX_COOKIE_FIELD_BYTES
}

/// 夸克凭据（完整 Cookie）。
///
/// - 值在 Drop 时清零；
/// - `Debug` 只输出字段数与是否含登录 Cookie，绝不打印值；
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
                "没有识别到夸克 Cookie，请粘贴包含 __pus/__puus 的整段 Cookie",
            ));
        }
        Self::from_fields(fields)
    }

    /// 扫码会话的临时 Cookie：不要求已经包含登录 Cookie。
    pub(crate) fn empty() -> Self {
        Self { fields: Vec::new() }
    }

    pub(crate) fn from_session_fields(fields: Vec<(String, String)>) -> Self {
        Self {
            fields: normalize_fields(fields),
        }
    }

    pub(crate) fn from_fields(fields: Vec<(String, String)>) -> CloudResult<Self> {
        let credential = Self::from_session_fields(fields);
        if credential.field_count() == 0 {
            return Err(CloudError::new(
                CloudErrorKind::InvalidInput,
                "没有识别到夸克 Cookie，请粘贴包含 __pus/__puus 的整段 Cookie",
            ));
        }
        if !credential.has_auth_cookie() {
            return Err(CloudError::new(
                CloudErrorKind::InvalidInput,
                "夸克 Cookie 缺少登录字段：__pus、__puus 或 ctoken",
            ));
        }
        Ok(credential)
    }

    /// 生成 `Cookie` 请求头的值。只在发请求 / 导出时调用，不要写日志。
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

    /// 是否包含任一夸克登录 Cookie。
    pub fn has_auth_cookie(&self) -> bool {
        self.fields
            .iter()
            .any(|(key, _)| AUTH_COOKIES.iter().any(|name| key.eq_ignore_ascii_case(name)))
    }

    /// Cookie 里的账号 id（`__uid` 或 `b-user-id`）。
    pub fn user_id(&self) -> Option<&str> {
        self.fields
            .iter()
            .find(|(key, _)| {
                key.eq_ignore_ascii_case("__uid") || key.eq_ignore_ascii_case("b-user-id")
            })
            .map(|(_, value)| value.as_str())
            .map(|value| value.split('_').next().unwrap_or(value))
            .filter(|value| !value.is_empty())
    }

    /// 合并响应里的 `Set-Cookie`。返回是否有变化（用于 dirty 标记）。
    ///
    /// 只处理 `name=value` 与 `Max-Age<=0` 的删除；`Expires` 的日期解析
    /// 交给服务端（夸克轮换的是会话 Cookie，不带过去时间）。
    pub(crate) fn merge_set_cookie_headers(&mut self, headers: &HeaderMap) -> bool {
        let values: Vec<String> = headers
            .get_all(SET_COOKIE)
            .iter()
            .filter_map(|value| value.to_str().ok())
            .map(str::to_owned)
            .collect();
        self.merge_set_cookie_values(values.iter().map(String::as_str))
    }

    pub(crate) fn merge_set_cookie_values<'a>(
        &mut self,
        values: impl Iterator<Item = &'a str>,
    ) -> bool {
        let mut changed = false;
        for raw in values {
            for part in split_set_cookie(raw) {
                changed |= self.apply_set_cookie(part);
            }
        }
        changed
    }

    fn apply_set_cookie(&mut self, raw: &str) -> bool {
        let raw = raw.trim();
        if raw.is_empty() {
            return false;
        }
        let (pair, attrs) = raw.split_once(';').unwrap_or((raw, ""));
        let Some((name, value)) = pair.split_once('=') else {
            return false;
        };
        let name = name.trim();
        if name.is_empty() || bad_key(name) {
            return false;
        }
        let value = unquote(value.trim());
        if is_deletion(attrs) {
            let before = self.fields.len();
            self.fields
                .retain(|(key, _)| !key.eq_ignore_ascii_case(name));
            return self.fields.len() != before;
        }
        // 评审 #11：响应轮换来的键值同样受长度上限约束；超限跳过。
        if !field_within_limit(name, &value) {
            return false;
        }
        if let Some((_, existing)) = self
            .fields
            .iter_mut()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
        {
            if *existing == value {
                return false;
            }
            *existing = value;
            return true;
        }
        self.fields.push((name.to_owned(), value));
        true
    }

    /// 导出当前完整 Cookie，供调用方写入安全存储。
    ///
    /// 返回值是账号级凭据，**不要**写日志、不要放进错误信息或调试面板。
    pub fn export_json(&self) -> String {
        json!({
            "v": 1,
            "kind": "cookie",
            "cookie": self.cookie_header(),
            "savedAt": now_secs(),
        })
        .to_string()
    }

}

impl fmt::Debug for Credential {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Credential")
            .field("fields", &self.fields.len())
            .field("has_auth_cookie", &self.has_auth_cookie())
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

fn normalize_fields(fields: Vec<(String, String)>) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::with_capacity(fields.len());
    for (key, value) in fields {
        let key = key.trim();
        if key.is_empty() || bad_key(key) {
            continue;
        }
        let value = value.trim();
        if !field_within_limit(key, value) {
            continue;
        }
        if let Some((_, existing)) = out.iter_mut().find(|(name, _)| name == key) {
            *existing = value.to_owned();
        } else {
            out.push((key.to_owned(), value.to_owned()));
        }
    }
    out
}

/// 解析多种 Cookie 粘贴格式，返回保持出现顺序的键值对。
///
/// 非法键（`Path`、`Domain`、`Expires`、`HttpOnly`、数字键等）会被过滤；
/// 同名键后出现的值覆盖先出现的值，但保留第一次出现的位置。
pub fn parse_cookie_string(raw: &str) -> Vec<(String, String)> {
    let text = raw.trim();
    let mut fields: Vec<(String, String)> = Vec::new();
    if text.is_empty() {
        return fields;
    }

    if text.starts_with('[') || text.starts_with('{') {
        if let Ok(value) = serde_json::from_str::<Value>(text) {
            let mut parsed = Vec::new();
            match &value {
                Value::Array(items) => {
                    parse_json_cookie_items(items, &mut parsed);
                }
                Value::Object(map) => {
                    if let Some(Value::String(cookie)) = map.get("cookie") {
                        if let Ok(nested) = serde_json::from_str::<Value>(cookie) {
                            if let Value::Array(items) = &nested {
                                parse_json_cookie_items(items, &mut parsed);
                            }
                        }
                        if parsed.is_empty() {
                            parsed = parse_cookie_string(cookie);
                        }
                    } else if let Some(Value::Array(items)) = map
                        .get("cookies")
                        .or_else(|| map.get("data"))
                        .filter(|value| value.is_array())
                    {
                        parse_json_cookie_items(items, &mut parsed);
                    } else {
                        for (name, value) in map {
                            if let Some(text) = json_scalar(Some(value)) {
                                push_pair(&mut parsed, name, &text);
                            }
                        }
                    }
                }
                _ => {}
            }
            parsed.retain(|(key, _)| !bad_key(key));
            if !parsed.is_empty() {
                return parsed;
            }
        }
    }

    for line in text.lines() {
        let trimmed = line.trim();
        let line = trimmed.strip_prefix("#HttpOnly_").unwrap_or(trimmed);
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let mut line = clean_line(line);
        let mut lower = line.to_ascii_lowercase();
        for prefix in [
            "-h ",
            "-h'",
            "--cookie ",
            "-b ",
            "cookie:",
            "set-cookie:",
            "\"cookie:",
            "'cookie:",
        ] {
            if lower.starts_with(prefix) {
                line = clean_line(&line[prefix.len()..]);
                lower = line.to_ascii_lowercase();
                break;
            }
        }
        if lower.starts_with("cookie:") {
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
            // Netscape 的第一列是域名（`.quark.cn` 或精确 host 如
            // `drive-pc.quark.cn`），名字在第 6 列；Chrome DevTools 的表格是
            // Name / Value / Domain...，名字在前两列、域在第 3 列。Cookie 名
            // 不会含 `.`，所以第一列带点的一律按 Netscape 域名行处理（含精确
            // host——原来只认前导点，精确 host 行会掉进表格分支被 bad_key
            // 的 `.` 过滤静默丢弃）。
            if parts.len() >= 7 && parts[0].contains('.') {
                if domain_allowed(parts[0]) {
                    push_pair(&mut fields, parts[5], parts[6]);
                }
            } else if parts.len() >= 2 && !parts[1].is_empty() {
                // 表格分支也要过域检查：多域表格导出（某些 Cookie 管理工具的
                // 全浏览器导出）会把其它站点的 Cookie 混进来。标准 DevTools
                // 布局第 3 列是 Domain；没有域列的表格无从判断，保持放行。
                if parts.len() >= 3 && !domain_allowed(parts[2]) {
                    continue;
                }
                if !fields.iter().any(|(key, _)| key == parts[0]) {
                    push_pair(&mut fields, parts[0], parts[1]);
                }
            }
            continue;
        }
        if line.contains(';') {
            line_strip_prefix(&mut fields, &line);
            continue;
        }
        if let Some((key, value)) = line.split_once('=') {
            push_pair(&mut fields, key, value);
        }
    }

    fields.retain(|(key, _)| !bad_key(key));
    fields
}

fn parse_json_cookie_items(items: &[Value], parsed: &mut Vec<(String, String)>) {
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
        let Some(value) = object
            .get("value")
            .and_then(|value| json_scalar(Some(value)))
        else {
            continue;
        };
        let domain = object
            .get("domain")
            .or_else(|| object.get("host"))
            .and_then(|value| json_str(Some(value)))
            .unwrap_or("");
        if !domain_allowed(domain) {
            continue;
        }
        push_pair(parsed, &name, &value);
    }
}

fn domain_allowed(domain: &str) -> bool {
    let domain = domain.trim().trim_start_matches('.').to_ascii_lowercase();
    domain.is_empty() || domain == "quark.cn" || domain.ends_with(".quark.cn")
}

fn clean_line(line: &str) -> String {
    let mut text = line.trim().trim_end_matches('\\').trim();
    loop {
        let next = text
            .trim_matches('"')
            .trim_matches('\'')
            .trim();
        if next == text {
            break;
        }
        text = next;
    }
    text.to_owned()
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
    let value = unquote(value.trim());
    if key.is_empty() || bad_key(key) || !field_within_limit(key, &value) {
        return;
    }
    if let Some((_, existing)) = fields.iter_mut().find(|(name, _)| name == key) {
        *existing = value;
        return;
    }
    fields.push((key.to_owned(), value));
}

fn unquote(value: &str) -> String {
    if value.len() >= 2 && value.starts_with('"') && value.ends_with('"') {
        let inner = &value[1..value.len() - 1];
        return inner.replace("\\\"", "\"").replace("\\\\", "\\");
    }
    value.to_owned()
}

fn bad_key(key: &str) -> bool {
    let lower = key.to_ascii_lowercase();
    if key.is_empty() {
        return true;
    }
    if [
        " ",
        "expires",
        "max-age",
        "httponly",
        "path",
        "domain",
        "samesite",
        "secure",
        "priority",
        "partitioned",
    ]
    .iter()
    .any(|token| lower.contains(token))
    {
        return true;
    }
    key.chars().all(|ch| ch.is_ascii_digit()) || key.contains('.')
}

/// 一条 `Set-Cookie` 头里可能塞了多个 Cookie（逗号分隔），但 `Expires`
/// 的日期也含逗号。只在逗号后面看起来像 `name=` 时才切分。
fn split_set_cookie(raw: &str) -> Vec<&str> {
    let bytes = raw.as_bytes();
    let mut parts = Vec::new();
    let mut start = 0;
    let mut index = 0;
    let mut quoted = false;
    while index < bytes.len() {
        let byte = bytes[index];
        if byte == b'"' && (index == 0 || bytes[index - 1] != b'\\') {
            quoted = !quoted;
        }
        if byte == b',' && !quoted {
            let mut next = index + 1;
            while next < bytes.len() && (bytes[next] == b' ' || bytes[next] == b'\t') {
                next += 1;
            }
            let mut cursor = next;
            let mut valid = true;
            while cursor < bytes.len() && bytes[cursor] != b'=' {
                let byte = bytes[cursor];
                if byte == b';'
                    || byte == b','
                    || byte == b' '
                    || byte == b'\t'
                    || byte == b'\r'
                    || byte == b'\n'
                {
                    valid = false;
                    break;
                }
                cursor += 1;
            }
            if valid && cursor < bytes.len() && bytes[cursor] == b'=' && cursor > next {
                parts.push(&raw[start..index]);
                start = index + 1;
            }
        }
        index += 1;
    }
    parts.push(&raw[start..]);
    parts
}

fn is_deletion(attrs: &str) -> bool {
    attrs.split(';').any(|attribute| {
        let lower = attribute.trim().to_ascii_lowercase();
        match lower.strip_prefix("max-age=") {
            Some(value) => value
                .trim()
                .parse::<i64>()
                .map(|seconds| seconds <= 0)
                .unwrap_or(false),
            None => false,
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plain_pairs_and_last_value_wins() {
        let fields = parse_cookie_string("__puus=one; __pus=two; __puus=three");
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[0], ("__puus".into(), "three".into()));
        assert_eq!(fields[1], ("__pus".into(), "two".into()));
    }

    #[test]
    fn parses_browser_cookie_header_and_quotes() {
        let fields = parse_cookie_string("Cookie: __puus=one; ctoken=two");
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[0].0, "__puus");
        let fields = parse_cookie_string("\"Cookie: __puus=one; ctoken=two\"");
        assert_eq!(fields[0].0, "__puus");
        assert_eq!(fields[1].1, "two");
    }

    #[test]
    fn parses_curl_headers_on_their_own_lines() {
        let raw = "curl 'https://pan.quark.cn/' \\\n  -H 'cookie: __puus=one; ctoken=two' \\\n  -H 'accept: */*'";
        let fields = parse_cookie_string(raw);
        let keys: Vec<&str> = fields.iter().map(|(key, _)| key.as_str()).collect();
        assert_eq!(keys, ["__puus", "ctoken"]);
        assert_eq!(fields[1].1, "two");
    }

    #[test]
    fn parses_edit_this_cookie_json_and_filters_other_domains() {
        let raw = r#"[
            {"domain":".quark.cn","name":"__puus","value":"one"},
            {"domain":"drive-pc.quark.cn","name":"ctoken","value":"two"},
            {"domain":".baidu.com","name":"BDUSS","value":"x"}
        ]"#;
        let fields = parse_cookie_string(raw);
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[0], ("__puus".into(), "one".into()));
        let wrapped = r#"{"cookies":[{"name":"__pus","value":"three"}]}"#;
        assert_eq!(parse_cookie_string(wrapped)[0], ("__pus".into(), "three".into()));
        let with_cookie = r#"{"cookie":"__puus=four; __pus=five"}"#;
        assert_eq!(parse_cookie_string(with_cookie).len(), 2);
    }

    #[test]
    fn parses_devtools_table_and_netscape() {
        let table = "# Netscape HTTP Cookie File\n#HttpOnly_.quark.cn\tTRUE\t/\tTRUE\t0\t__puus\tone\n.quark.cn\tTRUE\t/\tTRUE\t0\tctoken\ttwo";
        let fields = parse_cookie_string(table);
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[0], ("__puus".into(), "one".into()));
        let devtools = "Name\tValue\tDomain\tPath\tExpires\tSize\tHttpOnly\n__pus\tone\t.quark.cn\t/\t0\t1\ttrue";
        let fields = parse_cookie_string(devtools);
        assert_eq!(fields.len(), 1);
        assert_eq!(fields[0], ("__pus".into(), "one".into()));
    }

    #[test]
    fn devtools_table_filters_other_domains() {
        // 多域表格导出（某些 Cookie 管理工具的全浏览器导出）：只保留夸克域
        // 条目，其它站点的 Cookie 不得混入 Credential。
        let table = concat!(
            "Name\tValue\tDomain\tPath\tExpires\tSize\tHttpOnly\n",
            "__pus\tone\t.quark.cn\t/\t0\t1\ttrue\n",
            "BDUSS\ttwo\t.baidu.com\t/\t0\t1\ttrue\n",
            "__puus\tthree\tquark.cn\t/\t0\t1\ttrue\n",
            "sessionid\tfour\t.example.org\t/\t0\t1\ttrue\n",
        );
        let fields = parse_cookie_string(table);
        assert_eq!(fields.len(), 2);
        assert_eq!(fields[0], ("__pus".into(), "one".into()));
        assert_eq!(fields[1], ("__puus".into(), "three".into()));
    }

    #[test]
    fn parses_exact_host_netscape_entries() {
        // 精确 host 域条目（无前导点）也是 Netscape 行：原来会掉进表格分支
        // 被 bad_key 的 `.` 过滤静默丢弃，全精确 host 的 cookies.txt 解析为空。
        let raw = concat!(
            "drive-pc.quark.cn\tTRUE\t/\tTRUE\t0\t__puus\tone\n",
            "pan.quark.cn\tTRUE\t/\tTRUE\t0\tctoken\ttwo\n",
            "#HttpOnly_uop.quark.cn\tTRUE\t/\tTRUE\t0\t__pus\tthree\n",
        );
        let fields = parse_cookie_string(raw);
        assert_eq!(fields.len(), 3);
        assert_eq!(fields[0], ("__puus".into(), "one".into()));
        assert_eq!(fields[1], ("ctoken".into(), "two".into()));
        assert_eq!(fields[2], ("__pus".into(), "three".into()));
        // 精确 host 也要过域检查：其它站点的精确 host 条目照旧丢弃。
        let mixed = "drive-pc.quark.cn\tTRUE\t/\tTRUE\t0\t__pus\tone\nevil.com\tTRUE\t/\tTRUE\t0\t__pus\ttwo";
        let fields = parse_cookie_string(mixed);
        assert_eq!(fields.len(), 1);
        assert_eq!(fields[0], ("__pus".into(), "one".into()));
    }

    #[test]
    fn filters_cookie_attributes_and_junk_keys() {
        let fields = parse_cookie_string(
            "Path=/; Domain=.quark.cn; Expires=Wed; HttpOnly; SameSite=Lax; 123=4; a.b=5; __puus=one",
        );
        assert_eq!(fields, vec![("__puus".to_owned(), "one".to_owned())]);
        assert!(parse_cookie_string("   ").is_empty());
    }

    #[test]
    fn credential_requires_an_auth_cookie() {
        assert!(Credential::parse("__puus=one").is_ok());
        assert!(Credential::parse("__pus=one").is_ok());
        assert!(Credential::parse("ctoken=one").is_ok());
        let error = Credential::parse("b-user-id=1; __uid=2").err().unwrap();
        assert_eq!(error.kind(), CloudErrorKind::InvalidInput);
        assert!(error.message().contains("__puus"));
        assert!(Credential::parse("").is_err());
    }

    #[test]
    fn credential_debug_and_errors_never_print_values() {
        let credential =
            Credential::parse("__puus=TOP-SECRET-PUUS; __pus=SECRET-PUS; ctoken=SECRET-CTOKEN")
                .unwrap();
        let text = format!("{credential:?}");
        assert!(!text.contains("TOP-SECRET-PUUS"));
        assert!(!text.contains("SECRET-PUS"));
        assert!(text.contains("redacted"));
        assert_eq!(credential.field_count(), 3);
        assert!(credential.has_auth_cookie());
        let header = credential.cookie_header();
        assert!(header.starts_with("__puus=TOP-SECRET-PUUS"));
        let exported = credential.export_json();
        assert!(exported.contains("\"kind\":\"cookie\""));
        assert!(exported.contains("TOP-SECRET-PUUS"));
    }

    #[test]
    fn user_id_comes_from_uid_cookies() {
        let credential = Credential::parse("__puus=one; __uid=12345; b-user-id=67890").unwrap();
        assert_eq!(credential.user_id(), Some("12345"));
        let credential = Credential::parse("__puus=one; b-user-id=67890_abc").unwrap();
        assert_eq!(credential.user_id(), Some("67890"));
    }

    #[test]
    fn merge_updates_adds_and_deletes_cookies() {
        let mut credential = Credential::parse("__puus=old; __pus=keep").unwrap();
        assert!(credential.merge_set_cookie_values(
            ["__puus=new; Path=/; HttpOnly", "ctoken=extra; Max-Age=3600"].into_iter()
        ));
        assert_eq!(
            credential.cookie_header(),
            "__puus=new; __pus=keep; ctoken=extra"
        );
        assert!(credential.merge_set_cookie_values(["__pus=gone; Max-Age=0"].into_iter()));
        assert_eq!(credential.cookie_header(), "__puus=new; ctoken=extra");
        assert!(!credential.merge_set_cookie_values(["__puus=new; Path=/"].into_iter()));
    }

    #[test]
    fn merge_handles_multiple_cookies_and_expires_commas() {
        let mut credential = Credential::parse("__puus=old").unwrap();
        credential.merge_set_cookie_values(
            ["__puus=new; Expires=Wed, 09 Jun 2027 10:18:14 GMT; Path=/, ctoken=two; Path=/"]
                .into_iter(),
        );
        assert_eq!(credential.cookie_header(), "__puus=new; ctoken=two");
    }

    #[test]
    fn oversized_cookie_fields_are_skipped() {
        // 评审 #11：键值长度上限。超限条目按非法键的既有口径跳过；
        // 全部超限时由 Credential::parse 的既有校验失败兜底，不新造错误类型。
        let oversized = "x".repeat(MAX_COOKIE_FIELD_BYTES + 1);
        let fields = parse_cookie_string(&format!("__puus={oversized}; ctoken=two"));
        assert_eq!(fields.len(), 1);
        assert_eq!(fields[0], ("ctoken".to_owned(), "two".to_owned()));

        // 恰好到上限的保留。
        let edge = "x".repeat(MAX_COOKIE_FIELD_BYTES);
        let fields = parse_cookie_string(&format!("__puus={edge}"));
        assert_eq!(fields.len(), 1);

        // 超限的键同样跳过。
        let fields = parse_cookie_string(&format!("{oversized}=v; ctoken=two"));
        assert_eq!(fields.len(), 1);

        let error = Credential::parse(&format!("__puus={oversized}")).unwrap_err();
        assert_eq!(error.kind(), CloudErrorKind::InvalidInput);
    }

    #[test]
    fn oversized_set_cookie_merge_is_skipped() {
        // 评审 #11：响应 Set-Cookie 合并同口径受限；超限条目跳过
        // （返回无变化），既有字段不被覆盖。
        let oversized = "x".repeat(MAX_COOKIE_FIELD_BYTES + 1);
        let mut credential = Credential::parse("__puus=old; __pus=keep").unwrap();
        assert!(!credential.merge_set_cookie_values(
            [format!("__pus={oversized}; Path=/").as_str()].into_iter()
        ));
        assert!(!credential.merge_set_cookie_values(
            [format!("{oversized}=v; Path=/").as_str()].into_iter()
        ));
        assert_eq!(credential.cookie_header(), "__puus=old; __pus=keep");
    }
}
