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
        // 服务器声明了 httpsRequired 就绝不用明文线路——和运行期 routes::priority
        // 同一条规则；否则登录回填的地址必然连不上（明文会被运行期拒绝）。
        let eligible = server
            .routes
            .iter()
            .filter(|route| route.origin().len() <= 512)
            .filter(|route| !server.https_required || route.secure());
        // 优先局域网直连，其次普通线路，最后才考虑中继：中继带宽小，只适合兜底。
        // 同级里 https 排在明文之前（键的最后一位取 !secure）：与运行期
        // routes::priority 的顺序一致，登录建议的地址不会和运行期实际尝试的顺序打架。
        let ranked = eligible
            .min_by_key(|route| (route.relay, !route.local, !route.secure()))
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
        let http = Http::new()?;
        self.start_with(&http, device_name)
    }

    /// [`Login::start`] 的实际执行体。传输层单独成参数，测试可以注入假实现
    /// 跑完整 PIN 流程；生产路径就是 [`Http`]。
    fn start_with(&self, http: &dyn Transport, device_name: &str) -> Result<(String, String), ApiError> {
        let name = device_name.trim();
        if name.is_empty() || name.chars().count() > 64 || name.chars().any(char::is_control) {
            return Err(ApiError::invalid("device_name"));
        }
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
        // 锁只保护会话表的写入；申请 PIN 的网络 I/O 已经在锁外完成。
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
        let http = Http::new()?;
        self.poll_with(&http, session)
    }

    /// [`Login::poll`] 的实际执行体。
    ///
    /// 锁纪律：`sessions` 只在「查状态」和「写回」两处短暂持有，**所有阻塞的
    /// 网络 I/O（PIN 轮询、资源发现）都在锁外做**。旧实现全程持锁，一次慢轮询
    /// （连接 5s / 总 15s，发现又是另一套 5s/15s）能把锁押到 ~30s，期间
    /// cancel / start / 其它会话的轮询全部排队——三端都在 UI 线程调这些接口，
    /// Android 上就是 ANR。
    fn poll_with(&self, http: &dyn Transport, session: &str) -> Result<Value, ApiError> {
        // 1) 锁内：查状态、拷出凭据，立即放锁。
        let (device, pin) = {
            let mut sessions = self.lock()?;
            let Some(item) = sessions.get(session) else {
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
            (item.device.clone(), item.pin.clone())
        };

        // 2) 锁外：轮询 token。
        let token = match http.poll(&device, pin.id) {
            Ok(Some(token)) => token,
            Ok(None) => return Ok(poll_reply(Phase::AwaitingUser, Vec::new(), 2000)),
            Err(AuthError::Expired) => {
                self.cancel(session);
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

        // 2.5) 锁外轮询期间会话可能已被取消（用户关掉了登录窗口）：不再做资源
        // 发现，也不把 authorized 报给界面——否则用户关闭窗口后还会看到
        // 「登录成功」并填上服务器。
        if !self.session_exists(session) {
            return Ok(poll_reply(Phase::Expired, Vec::new(), 0));
        }

        // 3) 仍在锁外：拿到 token 就地换成服务器列表；失败则保留 token 语义上
        // 已授权，让 UI 看到明确的错误而不是「还在等」。
        let resources = http.resources(device.client_id(), &token)?;
        let mut servers: Vec<ServerChoice> =
            resources.servers.values().filter_map(ServerChoice::from_server).collect();
        // 在线优先、账号自有优先，名字稳定排序，UI 不必再排。
        servers.sort_by(|a, b| {
            (b.online, b.owned, &a.name).cmp(&(a.online, a.owned, &b.name))
        });

        // 4) 锁内写回。若锁外期间会话已被取消，结果直接丢弃，不复活会话，
        // 也不报 authorized（同 2.5：取消后界面不该再显示登录成功）。
        let mut sessions = self.lock()?;
        match sessions.get_mut(session) {
            Some(item) => {
                item.servers = Some(servers.clone());
                Ok(poll_reply(Phase::Authorized, servers, 0))
            }
            None => Ok(poll_reply(Phase::Expired, Vec::new(), 0)),
        }
    }

    /// 放弃一个会话（用户关掉登录窗口时调）。
    pub(crate) fn cancel(&self, session: &str) {
        if let Ok(mut sessions) = self.sessions.lock() {
            sessions.remove(session);
        }
    }

    /// 会话是否还在表里（锁外网络 I/O 前后各查一次，判断期间有没有被取消）。
    fn session_exists(&self, session: &str) -> bool {
        self.sessions.lock().map(|sessions| sessions.contains_key(session)).unwrap_or(false)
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

    // —— 可注入的假传输：start → poll → authorized / expired / rate-limit 全链路 ——

    use std::collections::VecDeque;
    use std::sync::mpsc;
    use crate::sources::plex::auth::Account;
    use url::Url;

    /// 按脚本依次返回 pin / poll / resources 的假传输。脚本耗尽后的兜底：
    /// pin 报内部错误、poll 报「还没授权」、resources 报内部错误——都不访问网络。
    struct FakeTransport {
        pins: Mutex<VecDeque<Result<Pin, AuthError>>>,
        polls: Mutex<VecDeque<Result<Option<String>, AuthError>>>,
        resources: Mutex<Option<String>>,
    }

    impl FakeTransport {
        fn new() -> Self {
            Self { pins: Mutex::new(VecDeque::new()), polls: Mutex::new(VecDeque::new()), resources: Mutex::new(None) }
        }
        fn push_pin(&self, result: Result<Pin, AuthError>) {
            self.pins.lock().unwrap().push_back(result);
        }
        fn push_poll(&self, result: Result<Option<String>, AuthError>) {
            self.polls.lock().unwrap().push_back(result);
        }
        fn set_resources(&self, document: &str) {
            *self.resources.lock().unwrap() = Some(document.to_owned());
        }
    }

    impl Transport for FakeTransport {
        fn pin(&self, _: &DeviceKey, _: &str) -> Result<Pin, AuthError> {
            self.pins.lock().unwrap().pop_front().unwrap_or_else(|| Err(AuthError::Failure(ApiError::internal())))
        }
        fn poll(&self, _: &DeviceKey, _: u64) -> Result<Option<String>, AuthError> {
            self.polls.lock().unwrap().pop_front().unwrap_or(Ok(None))
        }
        fn account(&self, _: &DeviceKey, _: &str) -> Result<Account, AuthError> {
            unreachable!("登录会话不走 account")
        }
        fn refresh(&self, _: &DeviceKey) -> Result<String, AuthError> {
            unreachable!("登录会话不走 refresh")
        }
        fn resources(&self, _: &str, _: &str) -> Result<discovery::Resources, ApiError> {
            match self.resources.lock().unwrap().as_deref() {
                Some(document) => discovery::parse(document.as_bytes()),
                None => Err(ApiError::internal()),
            }
        }
    }

    /// poll 里阻塞到测试放行；用来验证在途轮询不会挡住 cancel / start / 其它轮询。
    /// Transport 要求 Sync：mpsc 的 Sender / Receiver 都不是 Sync，各用 Mutex 包一层。
    /// `token` 非空时，放行后返回该 token（模拟「阻塞期间用户完成授权」）。
    struct BlockingTransport {
        entered: Mutex<mpsc::Sender<()>>,
        release: Mutex<mpsc::Receiver<()>>,
        token: Mutex<Option<String>>,
    }

    impl Transport for BlockingTransport {
        fn pin(&self, _: &DeviceKey, _: &str) -> Result<Pin, AuthError> {
            unreachable!("BlockingTransport 只用于 poll")
        }
        fn poll(&self, _: &DeviceKey, _: u64) -> Result<Option<String>, AuthError> {
            let _ = self.entered.lock().unwrap().send(());
            // 上限 10s：即使测试提前死掉，这里也不会永远挂着。
            let _ = self.release.lock().unwrap().recv_timeout(Duration::from_secs(10));
            Ok(self.token.lock().unwrap().clone())
        }
        fn account(&self, _: &DeviceKey, _: &str) -> Result<Account, AuthError> {
            unreachable!("BlockingTransport 只用于 poll")
        }
        fn refresh(&self, _: &DeviceKey) -> Result<String, AuthError> {
            unreachable!("BlockingTransport 只用于 poll")
        }
        fn resources(&self, _: &str, _: &str) -> Result<discovery::Resources, ApiError> {
            unreachable!("BlockingTransport 只用于 poll")
        }
    }

    fn test_pin(id: u64) -> Pin {
        Pin {
            id,
            auth_url: Url::parse("https://app.plex.tv/auth#?code=TEST").unwrap(),
            expires_at_ms: super::super::auth::now_ms().unwrap() + 300_000,
        }
    }

    const ONE_SERVER: &str = r#"[{"clientIdentifier":"srv","name":"Fixture","provides":"server",
        "accessToken":"TEST_TOKEN","connections":[{"uri":"https://lan.example.invalid","local":true}]}]"#;

    /// PIN 登录全链路：start 给出会话与官方地址；轮询依次经历「还没授权 →
    /// 限流 → 授权」；授权后服务器列表原样带出并缓存；cancel 之后会话消失。
    #[test]
    fn pin_login_runs_the_whole_chain_against_a_fake_transport() {
        let login = Login::default();
        let fake = FakeTransport::new();
        fake.push_pin(Ok(test_pin(7)));
        let (session, url) = login.start_with(&fake, "DV Player").unwrap();
        assert!(url.starts_with("https://app.plex.tv/auth"));

        fake.push_poll(Ok(None));
        let reply = login.poll_with(&fake, &session).unwrap();
        assert_eq!(reply["phase"], "awaiting_user");
        assert_eq!(reply["pollAfterMs"], 2000);

        fake.push_poll(Err(AuthError::RateLimited(Duration::from_secs(5))));
        let reply = login.poll_with(&fake, &session).unwrap();
        assert_eq!(reply["phase"], "awaiting_user");
        assert_eq!(reply["pollAfterMs"], 5000, "限流间隔要按服务端给的报给 UI");

        fake.push_poll(Ok(Some("TEST_TOKEN".into())));
        fake.set_resources(ONE_SERVER);
        let reply = login.poll_with(&fake, &session).unwrap();
        assert_eq!(reply["phase"], "authorized");
        assert_eq!(reply["servers"][0]["name"], "Fixture");
        assert_eq!(reply["servers"][0]["base"], "https://lan.example.invalid");

        // 已授权：后续轮询直接走缓存，不再消耗 poll 脚本（脚本已空）。
        let reply = login.poll_with(&fake, &session).unwrap();
        assert_eq!(reply["phase"], "authorized");

        login.cancel(&session);
        match login.poll_with(&fake, &session) {
            Err(error) => assert_eq!(error.code, "SESSION_UNKNOWN"),
            Ok(_) => panic!("取消后的会话不该还能轮询"),
        }
    }

    /// PIN 过期：轮询报 expired，会话被清掉，再轮询就是 SESSION_UNKNOWN。
    #[test]
    fn expired_pin_ends_the_session() {
        let login = Login::default();
        let fake = FakeTransport::new();
        fake.push_pin(Ok(test_pin(7)));
        let (session, _) = login.start_with(&fake, "DV Player").unwrap();
        fake.push_poll(Err(AuthError::Expired));
        let reply = login.poll_with(&fake, &session).unwrap();
        assert_eq!(reply["phase"], "expired");
        match login.poll_with(&fake, &session) {
            Err(error) => assert_eq!(error.code, "SESSION_UNKNOWN"),
            Ok(_) => panic!("过期会话必须被清掉"),
        }
    }

    /// 申请 PIN 被限流：start 报可重试的 RATE_LIMITED，不留下会话。
    #[test]
    fn rate_limited_start_is_reported_as_retryable() {
        let login = Login::default();
        let fake = FakeTransport::new();
        fake.push_pin(Err(AuthError::RateLimited(Duration::from_secs(30))));
        let error = login.start_with(&fake, "DV Player").unwrap_err();
        assert_eq!(error.code, "RATE_LIMITED");
        assert!(error.is_retryable());
        assert!(login.sessions.lock().unwrap().is_empty());
    }

    /// H1 回归：一轮 poll 的阻塞网络 I/O 在锁外进行——在途轮询期间
    /// cancel / start / 其它会话的轮询都不得被挡住（旧实现全程持锁，
    /// 三端都在 UI 线程调这些接口，Android 会 ANR）。
    #[test]
    fn in_flight_poll_does_not_block_cancel_start_or_other_polls() {
        let login = Login::default();
        let setup = FakeTransport::new();
        setup.push_pin(Ok(test_pin(1)));
        let (session_a, _) = login.start_with(&setup, "A").unwrap();
        setup.push_pin(Ok(test_pin(2)));
        let (session_b, _) = login.start_with(&setup, "B").unwrap();

        let (entered_tx, entered_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let blocking = BlockingTransport {
            entered: Mutex::new(entered_tx),
            release: Mutex::new(release_rx),
            token: Mutex::new(None),
        };
        let polled = session_a.clone();
        std::thread::scope(|scope| {
            let poller = scope.spawn(|| login.poll_with(&blocking, &polled));
            entered_rx.recv_timeout(Duration::from_secs(5)).expect("poll 应已进入网络 I/O");

            let started = Instant::now();
            login.cancel(&session_a);
            assert!(started.elapsed() < Duration::from_secs(1), "cancel 不该被在途 poll 阻塞");
            setup.push_pin(Ok(test_pin(3)));
            let (session_c, _) = login.start_with(&setup, "C").unwrap();
            assert!(started.elapsed() < Duration::from_secs(1), "start 不该被在途 poll 阻塞");
            let fast = FakeTransport::new();
            fast.push_poll(Ok(None));
            let reply = login.poll_with(&fast, &session_c).unwrap();
            assert_eq!(reply["phase"], "awaiting_user", "其它会话的轮询不该被阻塞");
            assert!(started.elapsed() < Duration::from_secs(1));

            release_tx.send(()).unwrap();
            let reply = poller.join().unwrap().unwrap();
            assert_eq!(reply["phase"], "awaiting_user");
        });
        // 锁外期间被 cancel 的会话不复活：写回时发现会话已不在，结果直接丢弃。
        let fast = FakeTransport::new();
        match login.poll_with(&fast, &session_a) {
            Err(error) => assert_eq!(error.code, "SESSION_UNKNOWN"),
            Ok(_) => panic!("被取消的会话不该在 poll 结束后复活"),
        }
        assert!(login.sessions.lock().unwrap().contains_key(&session_b));
    }

    /// C 回归：会话在锁外 poll 期间被取消后，即使 token 回来了，也不做资源
    /// 发现、不回填服务器、不把 authorized 报给界面——否则用户关掉登录窗口
    /// 后还会看到「登录成功」。
    #[test]
    fn cancel_during_poll_never_reports_authorized() {
        let login = Login::default();
        let setup = FakeTransport::new();
        setup.push_pin(Ok(test_pin(9)));
        let (session, _) = login.start_with(&setup, "A").unwrap();

        let (entered_tx, entered_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let blocking = BlockingTransport {
            entered: Mutex::new(entered_tx),
            release: Mutex::new(release_rx),
            token: Mutex::new(Some("TEST_TOKEN".into())),
        };
        let polled = session.clone();
        let reply = std::thread::scope(|scope| {
            let poller = scope.spawn(|| login.poll_with(&blocking, &polled));
            entered_rx.recv_timeout(Duration::from_secs(5)).expect("poll 应已进入网络 I/O");
            // 用户在浏览器授权完成前关掉了登录窗口。
            login.cancel(&session);
            release_tx.send(()).unwrap();
            poller.join().unwrap().unwrap()
        });
        assert_eq!(reply["phase"], "expired", "已取消的会话不该再报 authorized");
        assert!(reply["servers"].as_array().unwrap().is_empty(), "不该回填服务器列表");
        assert!(login.sessions.lock().unwrap().is_empty());
    }

    // —— L1：ServerChoice 排序 ——

    #[test]
    fn server_choice_prefers_https_within_the_same_tier() {
        // 同级（都局域网、非中继）里 https 排在明文之前：与运行期
        // routes::priority 的顺序一致，登录建议的地址不会和运行期实际
        // 尝试的顺序打架。
        let parsed = server(r#"[{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "accessToken":"TOKEN","connections":[
                {"uri":"http://lan.example.invalid","local":true},
                {"uri":"https://lan.example.invalid","local":true}
            ]}]"#);
        let choice = ServerChoice::from_server(&parsed).unwrap();
        assert_eq!(choice.base, "https://lan.example.invalid");
    }

    #[test]
    fn server_choice_never_picks_clear_text_when_https_is_required() {
        // httpsRequired=true 时明文线路不参与选择——哪怕它更「优先」（局域网）。
        let parsed = server(r#"[{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "accessToken":"TOKEN","httpsRequired":true,"connections":[
                {"uri":"http://lan.example.invalid","local":true},
                {"uri":"https://wan.example.invalid"}
            ]}]"#);
        let choice = ServerChoice::from_server(&parsed).unwrap();
        assert_eq!(choice.base, "https://wan.example.invalid");
        assert!(choice.https_required);
    }

    #[test]
    fn server_choice_is_dropped_when_https_is_required_but_only_clear_text_exists() {
        // httpsRequired=true 却只有明文线路：运行期 routes::priority 会拒绝
        // 全部线路，这台服务器必然不可用——登录时干脆不提供，免得建出一个
        // 永远连不上的源。
        let parsed = server(r#"[{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "accessToken":"TOKEN","httpsRequired":true,"connections":[
                {"uri":"http://lan.example.invalid","local":true}
            ]}]"#);
        assert!(ServerChoice::from_server(&parsed).is_none());
    }
}
