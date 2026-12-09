//! Plex 网页（PIN）登录。
//!
//! Plex 的账号登录不是「用户名 + 密码」，而是在官方页面完成授权：
//!
//! 1. 客户端带一份 Ed25519 设备密钥，向 `clients.plex.tv` 申请一个 PIN，
//!    拿到可在浏览器打开的 `auth_url`；
//! 2. 用户在浏览器里登录并点「授权」，Plex 把 token 挂到这个 PIN 上；
//! 3. 客户端轮询 PIN，拿到 `authToken` 后调资源发现，列出该账号可见的服务器。
//!
//! 这套流程的全部网络细节都在 [`auth`] 和 [`discovery`] 里，这里只做**会话管理**：
//! 把进行中的登录按 `session` 存起来供三端轮询，并在成功后给出「服务器 → 地址 → token」
//! 三项，让 UI 直接拼出一个普通的 Plex 媒体源配置。
//!
//! 约束：
//! - 设备密钥只在进程内存里，不落盘：进程重启后重新走一遍 PIN 登录即可，
//!   不存在「本机残留密钥」被误当成已登录的问题；
//! - `auth_url` 只从核心产出，UI 不拼接、不改写；
//! - token 只在 `servers` 结果里出现一次，之后由 UI 存进源配置。

use std::collections::BTreeMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde::Serialize;
use serde_json::{json, Value};

use super::auth::{AuthError, DeviceKey, Http, Pin, Transport};
use super::discovery;
use super::error::ApiError;

/// 一个 PIN 登录的最大存活时间。Plex 侧一般 5 分钟过期，留足余量后丢弃会话。
const SESSION_TTL: Duration = Duration::from_secs(600);
/// 同一时刻最多并行几个登录会话（三端各自可能开一个）。
const MAX_SESSIONS: usize = 8;

/// 轮询时给 UI 的下一步建议。
#[derive(Clone, Copy, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Phase {
    /// 等用户在浏览器里授权；UI 按 `pollAfterMs` 再来。
    AwaitingUser,
    /// 已拿到 token，正在/已经列完服务器。
    Authorized,
    /// PIN 过期或会话被丢弃，需要重新开始。
    Expired,
}

/// 一台该账号可见的 Plex 服务器。`base` 是要写进源配置的地址。
/// 服务器条目。字段名按 camelCase 输出：三端 DTO（Swift `machineId` /
/// `httpsRequired` / `productVersion`、Kotlin 同名、C# 驼峰策略）都按这个读。
/// 之前跟着 Rust 默认的 snake_case 输出，Swift 在「已授权」那一帧解码失败，
/// 界面显示「核心返回的不是合法 JSON」（2026-12-09 用户第二次报告）。
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ServerChoice {
    pub machine_id: String,
    pub name: String,
    pub base: String,
    pub token: String,
    pub owned: bool,
    pub online: bool,
    pub https_required: bool,
    pub product_version: Option<String>,
    /// 备用线路，UI 可一并写进源配置的 `lines`。
    pub lines: Vec<String>,
}

impl ServerChoice {
    fn from_server(server: &discovery::Server) -> Option<Self> {
        // 优先局域网直连，其次普通线路，最后才考虑中继：中继带宽小，只适合兜底。
        let ranked = server
            .routes
            .iter()
            .filter(|route| route.origin().len() <= 512)
            .min_by_key(|route| (route.relay, !route.local, route.secure()))
            .map(|route| route.origin())?;
        let lines = server
            .routes
            .iter()
            .map(|route| route.origin())
            .filter(|origin| *origin != ranked)
            .fold(Vec::new(), |mut all: Vec<String>, origin| {
                if !all.contains(&origin) && all.len() < 8 {
                    all.push(origin);
                }
                all
            });
        let token = server.token().unwrap_or_default().to_owned();
        if token.is_empty() {
            return None;
        }
        Some(Self {
            machine_id: server.machine_id.clone(),
            name: server.name.clone(),
            base: ranked,
            token,
            owned: server.owned,
            online: server.online,
            https_required: server.https_required,
            product_version: server.product_version.clone(),
            lines,
        })
    }
}

struct Session {
    device: DeviceKey,
    pin: Pin,
    /// 已授权后缓存服务器列表，避免每次轮询都打一次 plex.tv。
    servers: Option<Vec<ServerChoice>>,
    created: Instant,
}

/// 登录会话表。由 FFI 层持有一个实例。
#[derive(Default)]
pub(crate) struct Login {
    sessions: Mutex<BTreeMap<String, Session>>,
}

/// 轮询回复的唯一构造点。
///
/// 键名必须是 **camelCase**：三端 DTO（Swift `pollAfterMs`、Kotlin
/// `pollAfterMs`、C# `PollAfterMs` + camelCase policy）都按 camelCase 解码。
/// 之前这里写的是 `poll_after_ms`，Swift 的 `JSONDecoder` 直接抛
/// `keyNotFound`，界面显示成「登录状态读取失败」并结束会话，
/// 于是浏览器授权后永远回不来（2026-12-09 用户报告）。
fn poll_reply(phase: Phase, servers: Vec<ServerChoice>, poll_after_ms: u64) -> Value {
    json!({"phase": phase, "servers": servers, "pollAfterMs": poll_after_ms})
}

impl Login {
    /// 开始一次登录，返回会话 id 和浏览器地址。
    pub(crate) fn start(&self, device_name: &str) -> Result<(String, String), ApiError> {
        let name = device_name.trim();
        if name.is_empty() || name.chars().count() > 64 || name.chars().any(char::is_control) {
            return Err(ApiError::invalid("device_name"));
        }
        let http = Http::new()?;
        let device = DeviceKey::generate(client_id(), key_id())?;
        let pin = match http.pin(&device, name) {
            Ok(pin) => pin,
            Err(AuthError::Failure(error)) => return Err(error),
            Err(AuthError::RateLimited(_)) => {
                return Err(ApiError::new("RATE_LIMITED", "Plex login is rate limited").retryable())
            }
            Err(_) => return Err(ApiError::new("NEEDS_AUTH", "Plex login was rejected")),
        };
        let session = format!("plex-{}", self.next_serial());
        let url = pin.auth_url.to_string();
        let mut sessions = self.lock()?;
        sessions.retain(|_, item| item.created.elapsed() < SESSION_TTL);
        if sessions.len() >= MAX_SESSIONS {
            // 丢弃最旧的一个，让新登录总能开始。
            if let Some(oldest) = sessions
                .iter()
                .min_by_key(|(_, item)| item.created)
                .map(|(id, _)| id.clone())
            {
                sessions.remove(&oldest);
            }
        }
        sessions.insert(session.clone(), Session { device, pin, servers: None, created: Instant::now() });
        Ok((session, url))
    }

    /// 轮询一次。`Authorized` 时 `servers` 就是可写进源配置的服务器。
    pub(crate) fn poll(&self, session: &str) -> Result<Value, ApiError> {
        let mut sessions = self.lock()?;
        let Some(item) = sessions.get_mut(session) else {
            return Err(ApiError::new("SESSION_UNKNOWN", "This Plex login is not in progress"));
        };
        if item.created.elapsed() >= SESSION_TTL {
            sessions.remove(session);
            return Ok(poll_reply(Phase::Expired, Vec::new(), 0));
        }
        if let Some(servers) = &item.servers {
            return Ok(poll_reply(Phase::Authorized, servers.clone(), 0));
        }
        if item.pin.expires_at_ms <= super::auth::now_ms()? {
            sessions.remove(session);
            return Ok(poll_reply(Phase::Expired, Vec::new(), 0));
        }

        let http = Http::new()?;
        let token = match http.poll(&item.device, item.pin.id) {
            Ok(Some(token)) => token,
            Ok(None) => return Ok(poll_reply(Phase::AwaitingUser, Vec::new(), 2000)),
            Err(AuthError::Expired) => {
                sessions.remove(session);
                return Ok(poll_reply(Phase::Expired, Vec::new(), 0));
            }
            Err(AuthError::RateLimited(delay)) => {
                return Ok(poll_reply(
                    Phase::AwaitingUser,
                    Vec::new(),
                    u64::try_from(delay.as_millis()).unwrap_or(2000).clamp(1000, 30_000),
                ))
            }
            Err(AuthError::Failure(error)) => return Err(error),
            Err(AuthError::Reauthenticate) => {
                return Err(ApiError::new("NEEDS_AUTH", "Plex rejected the login poll"))
            }
        };

        // 拿到 token 就地换成服务器列表；失败则保留 token 语义上已授权，
        // 让 UI 看到明确的错误而不是「还在等」。
        let resources = discovery::load(item.device.client_id(), &token)?;
        let mut servers: Vec<ServerChoice> =
            resources.servers.values().filter_map(ServerChoice::from_server).collect();
        // 在线优先、账号自有优先，名字稳定排序，UI 不必再排。
        servers.sort_by(|a, b| {
            (b.online, b.owned, &a.name).cmp(&(a.online, a.owned, &b.name))
        });
        item.servers = Some(servers.clone());
        Ok(poll_reply(Phase::Authorized, servers, 0))
    }

    /// 放弃一个会话（用户关掉登录窗口时调）。
    pub(crate) fn cancel(&self, session: &str) {
        if let Ok(mut sessions) = self.sessions.lock() {
            sessions.remove(session);
        }
    }

    fn lock(&self) -> Result<std::sync::MutexGuard<'_, BTreeMap<String, Session>>, ApiError> {
        self.sessions.lock().map_err(|_| ApiError::internal())
    }

    fn next_serial(&self) -> u64 {
        use std::sync::atomic::{AtomicU64, Ordering};
        static NEXT: AtomicU64 = AtomicU64::new(1);
        NEXT.fetch_add(1, Ordering::Relaxed)
    }
}

/// 设备标识只用一次、只活在内存里：进程重启就换一个。
fn client_id() -> String {
    let mut bytes = [0u8; 16];
    let _ = getrandom::fill(&mut bytes);
    let hex: String = bytes.iter().map(|byte| format!("{byte:02x}")).collect();
    format!("dvplayer-{hex}")
}

fn key_id() -> String {
    let mut bytes = [0u8; 8];
    let _ = getrandom::fill(&mut bytes);
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_blank_and_control_device_names() {
        let login = Login::default();
        assert!(login.start("").is_err());
        assert!(login.start("   ").is_err());
        assert!(login.start("bad\nname").is_err());
    }

    #[test]
    fn unknown_session_is_a_named_error() {
        let login = Login::default();
        match login.poll("plex-missing") {
            Err(error) => assert_eq!(error.code, "SESSION_UNKNOWN"),
            Ok(_) => panic!("unknown session must not resolve"),
        }
    }

    /// 三端 DTO 都按 camelCase 解码这个外壳：键名 / phase 值漂一次就会
    /// 在界面上变成「登录状态读取失败」，而单测看不见网络。
    #[test]
    fn poll_reply_keeps_the_wire_contract() {
        for (phase, name) in [
            (Phase::AwaitingUser, "awaiting_user"),
            (Phase::Authorized, "authorized"),
            (Phase::Expired, "expired"),
        ] {
            let reply = poll_reply(phase, Vec::new(), 2000);
            assert_eq!(reply["phase"], name);
            assert_eq!(reply["pollAfterMs"], 2000, "键名必须是 camelCase");
            assert!(reply.get("poll_after_ms").is_none(), "不要再输出 snake_case 键");
            assert!(reply["servers"].is_array());
        }
    }

    /// 授权那一帧的服务器字段也必须是 camelCase：三端 DTO 都按驼峰读。
    #[test]
    fn server_choice_serializes_camel_case() {
        let choice = ServerChoice {
            machine_id: "srv".into(),
            name: "Mini".into(),
            base: "http://10.0.0.2:32400".into(),
            token: "t".into(),
            owned: true,
            online: true,
            https_required: true,
            product_version: Some("1.40".into()),
            lines: vec![],
        };
        let value = serde_json::to_value(&choice).unwrap();
        assert!(value.get("machineId").is_some(), "machineId");
        assert!(value.get("httpsRequired").is_some(), "httpsRequired");
        assert!(value.get("productVersion").is_some(), "productVersion");
        assert!(value.get("machine_id").is_none(), "不要 snake_case");
        let reply = poll_reply(Phase::Authorized, vec![choice], 0);
        assert!(reply["servers"][0].get("machineId").is_some());
    }

    #[test]
    fn cancel_is_idempotent() {
        let login = Login::default();
        login.cancel("plex-missing");
    }

    /// 解析一段资源 JSON，取第一台服务器。
    fn server(resource: &str) -> discovery::Server {
        let mut servers = discovery::parse(resource.as_bytes()).ok().unwrap().servers;
        servers.remove("server").unwrap()
    }

    #[test]
    fn server_choice_prefers_lan_over_remote_and_relay() {
        // 中继路由只有在本机和远程都不可用时才兜底：登录后带出的主地址
        // 必须先是局域网直连，而不是 relay（带宽小）。
        let parsed = server(r#"[{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "accessToken":"TOKEN","connections":[
                {"uri":"https://relay.example.invalid","relay":true},
                {"uri":"https://wan.example.invalid"},
                {"uri":"https://lan.example.invalid","local":true}
            ]}]"#);
        let choice = ServerChoice::from_server(&parsed).unwrap();
        assert_eq!(choice.base, "https://lan.example.invalid");
        // 其余线路都要带出来，主地址不再重复出现。
        assert_eq!(choice.lines.len(), 2);
        assert!(!choice.lines.iter().any(|line| line == &choice.base));
        assert!(choice.lines.iter().any(|line| line.contains("relay")));
    }

    #[test]
    fn server_choice_falls_back_to_relay_and_reports_lines_without_duplicates() {
        let parsed = server(r#"[{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "accessToken":"TOKEN","connections":[
                {"uri":"https://relay.example.invalid","relay":true},
                {"uri":"https://relay.example.invalid/","relay":true}
            ]}]"#);
        let choice = ServerChoice::from_server(&parsed).unwrap();
        assert_eq!(choice.base, "https://relay.example.invalid");
        // 同一地址的尾斜杠写法合并成一条，不会在 UI 里出现两条一样的线路。
        assert!(choice.lines.is_empty(), "{:?}", choice.lines);
    }

    #[test]
    fn server_choice_without_a_token_is_dropped() {
        // 没有 token 的服务器不能写进源配置：那会得到一个必然 401 的源。
        let parsed = server(r#"[{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "connections":[{"uri":"https://lan.example.invalid","local":true}]}]"#);
        assert!(ServerChoice::from_server(&parsed).is_none());
    }

    #[test]
    fn client_ids_are_unique_and_bounded() {
        let first = client_id();
        let second = client_id();
        assert_ne!(first, second);
        assert!(first.len() <= 64);
        assert!(first.starts_with("dvplayer-"));
    }
}
