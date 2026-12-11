use std::collections::HashMap;
use std::io::Read;
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

use reqwest::blocking::{Client, Response};
use reqwest::header::{HeaderValue, ACCEPT};
use reqwest::redirect::Policy;
use serde_json::{json, Value};

use super::error::ApiError;
use super::auth::now_ms;
use super::discovery::{token_header, Candidate};

const TTL: Duration = Duration::from_secs(300);
const COOLDOWN: Duration = Duration::from_secs(30);
const PROBE_BUDGET: Duration = Duration::from_secs(15);
const PER_ROUTE: Duration = Duration::from_secs(4);
const MAX_PMS_JSON: u64 = 8 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Failure { Unreachable, Mismatch, NeedsAuth, Forbidden, NotFound, Maintenance, Tls, Invalid, Cancelled }

impl Failure {
    fn code(self) -> &'static str {
        match self {
            Self::Unreachable => "ROUTE_UNREACHABLE",
            Self::Mismatch => "ROUTE_IDENTITY_MISMATCH",
            Self::NeedsAuth => "NEEDS_AUTH",
            Self::Forbidden => "PERMISSION_DENIED",
            Self::NotFound => "NOT_FOUND",
            Self::Maintenance => "NETWORK_UNAVAILABLE",
            Self::Tls => "TLS_ERROR",
            Self::Invalid => "PROVIDER_RESPONSE_INVALID",
            Self::Cancelled => "CANCELLED",
        }
    }

    fn into_error(self) -> ApiError {
        let error = ApiError::new(self.code(), match self {
            Self::Unreachable => "No verified Plex route is currently reachable",
            Self::Mismatch => "Plex route points to a different server",
            Self::NeedsAuth => "Plex server requires renewed authorization",
            Self::Forbidden => "Plex server denied this account access",
            Self::NotFound => "Plex item is not visible to this account",
            Self::Maintenance => "Plex server is temporarily unavailable",
            Self::Tls => "Plex route TLS validation failed",
            Self::Invalid => "Plex server returned an unexpected response",
            Self::Cancelled => "Plex route selection changed during probing",
        });
        if matches!(self, Self::Unreachable | Self::Maintenance) { error.retryable() } else { error }
    }

    fn stops_fallback(self) -> bool {
        matches!(self, Self::NeedsAuth | Self::Forbidden | Self::Maintenance | Self::Cancelled)
    }
}

struct Health {
    checked: Instant,
    checked_at_ms: u64,
    result: Result<u64, Failure>,
}

#[derive(Default)]
struct RouteState {
    generation: u64,
    bound_machine: Option<String>,
    server_name: Option<String>,
    preferred: Option<String>,
    strict: bool,
    allow_http: bool,
    current: Option<String>,
    health: HashMap<String, Health>,
    manual: Vec<Candidate>,
}

pub(crate) struct Routes {
    machine: String,
    client_id: String,
    token: HeaderValue,
    candidates: Vec<Candidate>,
    https_required: bool,
    http: Client,
    state: Mutex<RouteState>,
}

impl Routes {
    pub(crate) fn new(machine: String, client_id: String, token: &str, candidates: Vec<Candidate>, https_required: bool) -> Result<Self, ApiError> {
        let token = token_header(token).ok_or_else(|| Failure::NeedsAuth.into_error())?;
        // 强制 HTTP/1.1：Plex 的 `/video/:/transcode/universal/decision` 在
        // HTTP/2 下会以 400 Bad Request 拒绝带冒号段的路径（真机抓到 400 + HTML，
        // 换成 HTTP/1.1 立即通过）。其余接口两者都可用，统一走 1.1 最稳。
        let http = Client::builder()
            .redirect(Policy::none())
            .user_agent(format!("DVPlayer/{}", crate::sources::client_version()))
            .connect_timeout(Duration::from_secs(2))
            .timeout(Duration::from_secs(15))
            .http1_only()
            .build()
            .map_err(|_| ApiError::internal())?;
        Ok(Self { machine, client_id, token, candidates, https_required, http, state: Mutex::default() })
    }

    /// A manual URL is trusted by the user, but its client/source ID is not a
    /// PMS machineIdentifier. Bind the server identity after authentication.
    pub(crate) fn manual(client_id: String, token: &str, address: &str, proxy: &str) -> Result<Self, ApiError> {
        let route = Candidate::manual(&client_id, address)?;
        let https_required = route.secure();
        let mut routes = Self::new(String::new(), client_id, token, vec![route], https_required)?;
        if !proxy.trim().is_empty() {
            let proxy = crate::sources::normalize_proxy(proxy)
                .ok_or_else(|| ApiError::invalid("proxy"))?;
            routes.http = Client::builder()
                .redirect(Policy::none())
                .user_agent(format!("DVPlayer/{}", crate::sources::client_version()))
                .connect_timeout(Duration::from_secs(2))
                .timeout(Duration::from_secs(15))
                .http1_only()
                .proxy(reqwest::Proxy::all(&proxy).map_err(|_| ApiError::invalid("proxy"))?)
                .build().map_err(|_| ApiError::internal())?;
        }
        Ok(routes)
    }

    pub(crate) fn server_name(&self) -> Result<Option<String>, ApiError> {
        Ok(self.state()?.server_name.clone())
    }

    pub(crate) fn machine(&self) -> &str { &self.machine }

    pub(crate) fn list(&self) -> Result<Value, ApiError> {
        let state = self.state()?;
        let items = self.candidates.iter().chain(&state.manual).map(|route| {
            let mut item = route.public();
            item["preferred"] = json!(state.preferred.as_deref() == Some(&route.id));
            item["selected"] = json!(state.current.as_deref() == Some(&route.id));
            if let Some(health) = state.health.get(&route.id) {
                item["checked_at_ms"] = json!(health.checked_at_ms);
                item["rtt_ms"] = json!(health.result.ok());
                item["error_code"] = json!(health.result.err().map(Failure::code));
            } else {
                item["checked_at_ms"] = Value::Null;
                item["rtt_ms"] = Value::Null;
                item["error_code"] = Value::Null;
            }
            item
        }).collect::<Vec<_>>();
        Ok(json!({"routes":items,"strict_pin":state.strict,"allow_http":state.allow_http}))
    }

    pub(crate) fn set_policy(
        &self, preferred: Option<String>, strict: bool, allow_http: bool, addresses: &[String], restoring: bool,
        persist: impl FnOnce() -> Result<(), ApiError>,
    ) -> Result<Value, ApiError> {
        if strict && preferred.is_none() { return Err(ApiError::invalid("payload.route_id")); }
        if addresses.len() > 16 { return Err(ApiError::invalid("payload.manual_uris")); }
        if allow_http && self.https_required && !restoring { return Err(Failure::Tls.into_error()); }
        let mut manual = Vec::<Candidate>::new();
        for address in addresses {
            let route = Candidate::manual(&self.machine,address)?;
            if !self.candidates.iter().chain(&manual).any(|candidate| candidate.id == route.id) { manual.push(route); }
        }
        if !restoring && preferred.as_ref().is_some_and(|id| {
            !self.candidates.iter().chain(&manual).any(|route| &route.id == id)
        }) {
            return Err(ApiError::new("NOT_FOUND", "This Plex route is not in the resource list"));
        }
        let mut state = self.state()?;
        persist()?;
        state.generation += 1;
        state.preferred = preferred;
        state.strict = strict;
        state.allow_http = allow_http && !self.https_required;
        state.current = None;
        state.manual = manual;
        let RouteState { health, manual, .. } = &mut *state;
        health.retain(|id,_| self.candidates.iter().chain(manual.iter()).any(|route| &route.id == id));
        drop(state);
        self.list()
    }

    pub(crate) fn invalidate(&self) -> Result<(), ApiError> {
        let mut state = self.state()?;
        state.generation += 1;
        state.current = None;
        state.health.clear();
        Ok(())
    }

    pub(crate) fn pick(&self, force_probe: bool) -> Result<Candidate, ApiError> {
        self.choose(force_probe, None, |route, remaining| self.probe_identity(route, remaining))
    }

    pub(crate) fn probe(&self, check: impl Fn() -> Result<(), ApiError>) -> Result<Candidate, ApiError> {
        self.choose_checked(true,None,|route, remaining| self.probe_identity(route,remaining),check)
    }

    pub(crate) fn get_at(&self, route: &Candidate, path: &str, parameters: &[(&str, String)]) -> Result<Value, ApiError> {
        self.request(route, path, parameters).map_err(Failure::into_error)
    }

    pub(crate) fn generation(&self) -> Result<u64, ApiError> {
        Ok(self.state()?.generation)
    }

    pub(crate) fn ensure_generation(&self, generation: u64) -> Result<(), ApiError> {
        if self.generation()? == generation { Ok(()) } else { Err(Failure::Cancelled.into_error()) }
    }

    pub(crate) fn get(&self, path: &str, parameters: &[(&str, String)]) -> Result<Value, ApiError> {
        self.get_with_timeout(path, parameters, None)
    }

    /// 同 [`get`](Self::get)，但给每个 HTTP 请求一个显式超时预算（如库统计的
    /// `stats::FETCH_TIMEOUT`）；线路失败后的回退请求用同一预算。`None` 保持
    /// 客户端默认（15s）。预算是每请求的，不是整次调用的总预算——与其它源
    /// `send_with_timeout` 的口径一致。
    pub(crate) fn get_with_timeout(&self, path: &str, parameters: &[(&str, String)], timeout: Option<Duration>) -> Result<Value, ApiError> {
        let generation = self.generation()?;
        let first = self.pick(false)?;
        self.ensure_generation(generation)?;
        let response = match self.request_with_timeout(&first, path, parameters, timeout) {
            Ok(value) => Ok(value),
            Err(failure @ (Failure::Unreachable | Failure::Tls)) => {
                self.ensure_generation(generation)?;
                self.remember_failure(&first, failure)?;
                let second = self.choose(false, Some(&first.id), |route, remaining| self.probe_identity(route, remaining))?;
                self.ensure_generation(generation)?;
                self.request_with_timeout(&second, path, parameters, timeout).map_err(Failure::into_error)
            }
            Err(error) => Err(error.into_error()),
        };
        self.ensure_generation(generation)?;
        response
    }

    pub(crate) fn plan_url(&self, route: &Candidate, path: &str) -> Result<(String, HeaderValue), ApiError> {
        let url = route.endpoint(path)?;
        Ok((url.into(), self.token.clone()))
    }

    /// The v1 MediaSource interface represents one active player per source.
    /// PMS requires the client ID; a separate session ID is optional.
    pub(crate) fn timeline(&self, parameters: &[(&str, String)]) -> Result<(), ApiError> {
        let generation = self.generation()?;
        let route = self.pick(false)?;
        self.ensure_generation(generation)?;
        let response = self.send(&route, reqwest::Method::POST, "/:/timeline", parameters, None, None)
            .map_err(Failure::into_error)?;
        self.ensure_generation(generation)?;
        validate_status(&response).map_err(Failure::into_error)
    }

    pub(crate) fn timeline_at(&self, route: &Candidate,
        parameters: &[(&str, String)], session_identifier: &str,
    ) -> Result<(), ApiError> {
        {
            let state = self.state()?;
            if !self.candidates.iter().chain(&state.manual).any(|candidate| candidate.id == route.id)
                || priority(route, &state, self.https_required).is_none()
            {
                return Err(Failure::Cancelled.into_error());
            }
        }
        let response = self.send(route,reqwest::Method::POST,"/:/timeline",parameters,Some(session_identifier),None)
            .map_err(Failure::into_error)?;
        validate_status(&response).map_err(Failure::into_error)
    }

    fn request(&self, route: &Candidate, path: &str, parameters: &[(&str, String)]) -> Result<Value, Failure> {
        self.request_with_timeout(route, path, parameters, None)
    }

    fn request_with_timeout(&self, route: &Candidate, path: &str, parameters: &[(&str, String)], timeout: Option<Duration>) -> Result<Value, Failure> {
        read_json(self.send(route,reqwest::Method::GET,path,parameters,None,timeout)?)
    }

    fn send(&self, route: &Candidate, method: reqwest::Method, path: &str, parameters: &[(&str, String)],
        session: Option<&str>, timeout: Option<Duration>,
    ) -> Result<Response, Failure> {
        let mut url = route.endpoint(path).map_err(|_| Failure::Invalid)?;
        // Values include user-entered search text. Encode them as query values;
        // never assert on punctuation or rewrite percent escapes in the URL.
        if !parameters.is_empty() {
            url.query_pairs_mut().extend_pairs(parameters.iter().map(|(name, value)| (*name, value.as_str())));
        }
        let request = self.http.request(method,url.clone())
            .header(ACCEPT, "application/json").header("X-Plex-Product", "DVPlayer")
            .header("X-Plex-Version", crate::sources::client_version())
            .header("X-Plex-Device-Name", crate::sources::client_device())
            .header("X-Plex-Client-Identifier", &self.client_id)
            .header("X-Plex-Token", self.token.clone());
        let request = if let Some(session) = session {
            request.timeout(PER_ROUTE).header("X-Plex-Session-Identifier",session)
        } else { request };
        // 显式预算（如统计刷新的 8s）覆盖客户端默认；没给预算时保持原行为。
        let request = if let Some(timeout) = timeout { request.timeout(timeout) } else { request };
        request.send().map_err(|err| network(&err, route.secure()))
    }

    fn remember_failure(&self, route: &Candidate, error: Failure) -> Result<(), ApiError> {
        let mut state = self.state()?;
        state.health.insert(route.id.clone(), Health { checked: Instant::now(), checked_at_ms: now_ms()?, result: Err(error) });
        if state.current.as_deref() == Some(&route.id) { state.current = None; }
        Ok(())
    }

    fn choose(&self, force: bool, skip: Option<&str>,
              probe: impl Fn(&Candidate, Duration) -> Result<u64, Failure> + Sync) -> Result<Candidate, ApiError> {
        self.choose_checked(force, skip, probe, || Ok(()))
    }

    fn choose_checked(&self, force: bool, skip: Option<&str>,
        probe: impl Fn(&Candidate, Duration) -> Result<u64, Failure> + Sync,
        check: impl Fn() -> Result<(), ApiError>,
    ) -> Result<Candidate, ApiError> {
        check()?;
        let state = self.state()?;
        let generation = state.generation;
        let mut eligible: Vec<(Candidate, u8, bool, Option<u64>)> = self.candidates.iter().chain(&state.manual).filter_map(|route| {
            let class = priority(route, &state, self.https_required)?;
            if skip == Some(route.id.as_str()) { return None; }
            let cached = if force { None } else { state.health.get(&route.id) };
            if cached.is_some_and(|health| health.result.is_err() && health.checked.elapsed() < COOLDOWN) { return None; }
            let rtt = cached.filter(|value| value.checked.elapsed() < TTL).and_then(|health| health.result.ok());
            Some((route.clone(), class, state.current.as_deref() == Some(&route.id), rtt))
        }).collect();
        eligible.sort_by(|(a, level_a, current_a, rtt_a),(b, level_b, current_b, rtt_b)|
            (*level_a, !*current_a, rtt_a.unwrap_or(u64::MAX), a.id.as_str())
                .cmp(&(*level_b, !*current_b, rtt_b.unwrap_or(u64::MAX), b.id.as_str())));
        let deadline = Instant::now() + PROBE_BUDGET;
        drop(state);
        let mut mismatch = false;
        let mut tls = false;
        for group in eligible.chunk_by(|first, second| first.1 == second.1) {
            if let Some((route, _, _, _)) = group.iter().find(|(_, _, _, rtt)| rtt.is_some()) {
                check()?;
                return self.install(generation, route);
            }
            for batch in group.chunks(3) {
                let budget = deadline.saturating_duration_since(Instant::now()).min(PER_ROUTE);
                if budget.is_zero() { return Err(Failure::Unreachable.into_error()); }
                check()?;
                if self.state()?.generation != generation { return Err(Failure::Cancelled.into_error()); }
                let results = std::thread::scope(|scope| {
                    let tasks = batch.iter().map(|(route, _, _, _)| {
                        let probe = &probe;
                        scope.spawn(move || (route, probe(route, budget)))
                    }).collect::<Vec<_>>();
                    tasks.into_iter().map(|task| task.join().map_err(|_| ApiError::internal())).collect::<Result<Vec<_>, _>>()
                })?;
                let mut state = self.state()?;
                check()?;
                if state.generation != generation { return Err(Failure::Cancelled.into_error()); }
                let mut best = None::<(&Candidate, u64)>;
                let mut authoritative = None;
                for (route, result) in results {
                    state.health.insert(route.id.clone(), Health {
                        checked: Instant::now(), checked_at_ms: now_ms()?, result,
                    });
                    if let Err(failure) = &result {
                        // 现场定位「哪条线路、为什么不可达」。只打 schema+host+port，
                        // 不打查询串、token 或任何凭据。
                        let shown = route.endpoint("/").map(|endpoint| {
                            format!("{}://{}{}", endpoint.scheme(),
                                endpoint.host_str().unwrap_or("?"),
                                endpoint.port().map(|port| format!(":{port}")).unwrap_or_default())
                        }).unwrap_or_else(|_| "invalid".to_owned());
                        eprintln!("[plex] {}: {}", "plex.route", format!("{} failed: {failure:?} ({shown})", route.id));
                    }
                    match result {
                        Ok(rtt) if best.is_none_or(|(previous, speed)| (rtt, &route.id) < (speed, &previous.id)) => best = Some((route, rtt)),
                        Ok(_) => {}
                        Err(error) if error.stops_fallback() => authoritative = Some(error),
                        Err(Failure::Mismatch) => mismatch = true,
                        Err(Failure::Tls) => tls = true,
                        Err(_) => {}
                    }
                }
                if let Some((route, _)) = best {
                    state.current = Some(route.id.clone());
                    return Ok(route.clone());
                }
                if let Some(error) = authoritative { return Err(error.into_error()); }
            }
        }
        Err(if mismatch { Failure::Mismatch } else if tls { Failure::Tls } else { Failure::Unreachable }.into_error())
    }

    fn install(&self, generation: u64, route: &Candidate) -> Result<Candidate, ApiError> {
        let mut state = self.state()?;
        if state.generation != generation { return Err(Failure::Cancelled.into_error()); }
        state.current = Some(route.id.clone());
        Ok(route.clone())
    }

    fn probe_identity(&self, route: &Candidate, budget: Duration) -> Result<u64, Failure> {
        let started = Instant::now();
        // /identity is public. Verify known identities before sending credentials.
        let response = self.http.get(route.endpoint("/identity").map_err(|_| Failure::Invalid)?)
            .timeout(budget).header(ACCEPT, "application/json")
            .send().map_err(|error| network(&error, route.secure()))?;
        let identity = read_json(response)?;
        let machine = identity["MediaContainer"]["machineIdentifier"].as_str()
            .filter(|id| !id.is_empty() && id.len() <= 512 && !id.chars().any(char::is_control))
            .ok_or(Failure::Invalid)?;
        self.check_machine(machine)?;
        let remaining = budget.saturating_sub(started.elapsed());
        if remaining.is_zero() { return Err(Failure::Unreachable); }
        // The root normally contains both authentication proof and friendlyName.
        // A reverse proxy may serve HTML/redirect at /. /library/sections is an
        // authenticated fallback but does NOT normally contain machineIdentifier.
        let mut proof = self.authed_get(route, "/", remaining);
        if matches!(proof, Err(Failure::Invalid) | Err(Failure::NotFound)) {
            let remaining = budget.saturating_sub(started.elapsed());
            if remaining.is_zero() { return Err(Failure::Unreachable); }
            proof = self.authed_get(route, "/library/sections", remaining);
        }
        let proof = proof?;
        let data = proof.get("MediaContainer").filter(|value| value.is_object()).ok_or(Failure::Invalid)?;
        if let Some(proof_machine) = data.get("machineIdentifier") {
            if proof_machine.as_str() != Some(machine) { return Err(Failure::Mismatch); }
        }
        let mut state = self.state.lock().map_err(|_| Failure::Invalid)?;
        if state.bound_machine.as_deref().is_some_and(|bound| bound != machine) {
            return Err(Failure::Mismatch);
        }
        state.bound_machine = Some(machine.to_owned());
        if let Some(name) = data["friendlyName"].as_str().map(str::trim).filter(|name| !name.is_empty()) {
            state.server_name = Some(name.to_owned());
        }
        Ok(started.elapsed().as_millis() as u64)
    }

    /// 带 token 取一条 JSON，用于证明线路归属与鉴权。
    fn authed_get(&self, route: &Candidate, path: &str, budget: Duration) -> Result<Value, Failure> {
        let response = self.http.get(route.endpoint(path).map_err(|_| Failure::Invalid)?)
            .timeout(budget).header(ACCEPT, "application/json")
            .header("X-Plex-Client-Identifier", &self.client_id)
            .header("X-Plex-Token", self.token.clone())
            .send().map_err(|error| network(&error, route.secure()))?;
        read_json(response)
    }

    fn check_machine(&self, machine: &str) -> Result<(), Failure> {
        if !self.machine.is_empty() && self.machine != machine { return Err(Failure::Mismatch); }
        let state = self.state.lock().map_err(|_| Failure::Invalid)?;
        if state.bound_machine.as_deref().is_some_and(|bound| bound != machine) {
            Err(Failure::Mismatch)
        } else {
            Ok(())
        }
    }

    fn state(&self) -> Result<MutexGuard<'_, RouteState>, ApiError> {
        self.state.lock().map_err(|_| ApiError::internal())
    }
}

/// 线路优先级（数字小的先试）。
///
/// 明文 http 默认只在三种情况下参与：用户显式允许、Plex 服务器自身声明
/// `httpsRequired=false`（局域网直连是 Plex 的常态，证书通常只在 `*.plex.direct`
/// 域名上有效），或没有其它可用线路时作为最后兜底。否则 Plex 只在局域网提供
/// 明文线路、`plex.direct` 又被 DNS 代理劫持时，所有线路都会被判不可达。
fn priority(route: &Candidate, state: &RouteState, https_required: bool) -> Option<u8> {
    // 服务器声明了 httpsRequired 就绝不用明文。
    if !route.secure() && https_required { return None; }
    // 其余情况明文只在最后兜底：局域网直连是 Plex 常态，证书往往只覆盖
    // *.plex.direct，而该域名一旦被 DNS 代理劫持就整条 https 路线不可达。
    let insecure = if route.secure() { 0 } else if state.allow_http { 0 } else { 10 };
    if state.preferred.as_deref() == Some(&route.id) { return Some(0); }
    if state.strict { return None; }
    let base = if route.relay { 4 } else if !route.secure() { 3 } else if route.local { 1 } else { 2 };
    Some(base + insecure)
}

fn network(error: &reqwest::Error, secure: bool) -> Failure {
    if secure && error.is_connect() && !error.is_timeout() {
        // reqwest's backend error types differ on Rustls/SChannel/Secure Transport.
        // Do not surface its URL, only classify a TLS error when the backend says so.
        let mut source = std::error::Error::source(error);
        while let Some(current) = source {
            let message = current.to_string().to_ascii_lowercase();
            if message.contains("certificate") || message.contains("tls") || message.contains("ssl") { return Failure::Tls; }
            source = current.source();
        }
    }
    Failure::Unreachable
}

fn validate_status(response: &Response) -> Result<(), Failure> {
    match response.status().as_u16() {
        200..=299 => Ok(()),
        401 | 498 => Err(Failure::NeedsAuth),
        403 => Err(Failure::Forbidden),
        404 => Err(Failure::NotFound),
        429 | 503 => Err(Failure::Maintenance),
        500..=599 => Err(Failure::Unreachable),
        _ => Err(Failure::Invalid),
    }
}

fn read_json(response: Response) -> Result<Value, Failure> {
    let status = response.status().as_u16();
    let content_type = response.headers().get(reqwest::header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok()).unwrap_or("?").to_owned();
    let uri = response.url().clone();
    let shown = format!("{}://{}{}", uri.scheme(), uri.host_str().unwrap_or("?"),
        uri.port().map(|port| format!(":{port}")).unwrap_or_default());
    if !(200..=299).contains(&status) {
        eprintln!("[plex] {}: {}", "plex.http", format!("{shown} status={status}"));
        // 已经读过 body：用状态码直接分类，不再复用 response。
        return Err(match status {
            401 | 498 => Failure::NeedsAuth,
            403 => Failure::Forbidden,
            404 => Failure::NotFound,
            429 | 503 => Failure::Maintenance,
            500..=599 => Failure::Unreachable,
            _ => Failure::Invalid,
        });
    }
    validate_status(&response)?;
    let mut bytes = Vec::new();
    response.take(MAX_PMS_JSON + 1).read_to_end(&mut bytes).map_err(|_| Failure::Unreachable)?;
    if bytes.len() as u64 > MAX_PMS_JSON { return Err(Failure::Invalid); }
    serde_json::from_slice(&bytes).map_err(|error| {
        eprintln!("[plex] {}: {}", "plex.http", format!(
            "{shown} status={status} content-type={content_type} json-error={error}"));
        Failure::Invalid
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::plex::discovery;

    fn setup(https_required: bool) -> Routes {
        let resource = json!([{"clientIdentifier":"server","name":"Fixture","provides":"server",
            "accessToken":"TEST_TOKEN","connections":[
                {"uri":"https://lan.example.invalid","local":true},
                {"uri":"https://wan.example.invalid"},
                {"uri":"http://clear.example.invalid","local":true},
                {"uri":"https://relay.example.invalid","relay":true}
            ]}]).to_string();
        let mut servers = discovery::parse(resource.as_bytes()).ok().unwrap().servers;
        let server = servers.remove("server").unwrap();
        Routes::new(server.machine_id,"fixture".into(),"TEST_TOKEN",server.routes,https_required).ok().unwrap()
    }

    fn host(route: &Candidate) -> String {
        route.endpoint("/").ok().unwrap().host_str().unwrap().to_owned()
    }

    #[test]
    fn mismatch_uses_tls_fallback_but_auth_failure_does_not_switch_identity() {
        let routes = setup(false);
        let attempts = Mutex::new(Vec::new());
        let result = routes.choose(false, None, |route, _| {
            let name = host(route);
            attempts.lock().unwrap().push(name.clone());
            if name.starts_with("lan") { Err(Failure::Mismatch) } else { Ok(5) }
        }).ok().unwrap();
        assert_eq!(host(&result), "wan.example.invalid");
        assert_eq!(attempts.into_inner().unwrap(), ["lan.example.invalid","wan.example.invalid"]);
        routes.invalidate().ok().unwrap();
        let attempts = Mutex::new(Vec::new());
        let result = routes.choose(false,None,|route,_| {
            attempts.lock().unwrap().push(host(route));
            Err(Failure::NeedsAuth)
        });
        assert_eq!(result.err().unwrap().code, "NEEDS_AUTH");
        assert_eq!(attempts.into_inner().unwrap(), ["lan.example.invalid"]);
    }

    #[test]
    fn strict_pin_no_fallback_and_insecure_requires_explicit_opt_in() {
        let routes = setup(false);
        let http = routes.candidates.iter().find(|c| !c.secure()).unwrap();
        let lan = routes.candidates.iter().find(|c| c.secure() && c.local).unwrap();
        // httpsRequired=false 的服务器允许明文兜底（Plex 局域网常态），
        // 但固定 pin 失效时仍不得越过用户的选择。
        routes.set_policy(Some(http.id.clone()),true,false,&[],false,|| Ok(())).ok().unwrap();
        let result = routes.choose(false,None,|candidate,_| {
            assert_eq!(host(candidate),"clear.example.invalid");
            Err(Failure::Unreachable)
        });
        assert_eq!(result.err().unwrap().code, "ROUTE_UNREACHABLE");
        routes.set_policy(Some(http.id.clone()),true,true,&[],false,|| Ok(())).ok().unwrap();
        // 上一轮探测把这条线路记成失败并进入冷却，这里强制重新探测。
        assert_eq!(host(&routes.choose(true,None,|_,_| Ok(1)).ok().unwrap()),"clear.example.invalid");
        routes.set_policy(Some(lan.id.clone()),true,false,&[],false,|| Ok(())).ok().unwrap();
        let result = routes.choose(true,None,|candidate,_| {
            assert_eq!(host(candidate),"lan.example.invalid");
            Err(Failure::Unreachable)
        });
        assert_eq!(result.err().unwrap().code,"ROUTE_UNREACHABLE");
        assert_eq!(setup(true).set_policy(None,false,true,&[],false,|| Ok(())).err().unwrap().code, "TLS_ERROR");
    }

    #[test]
    fn network_change_rejects_a_late_probe() {
        let routes = setup(false);
        let result = routes.choose(false,None,|_,_| {
            routes.invalidate().ok().unwrap();
            Ok(1)
        });
        assert_eq!(result.err().unwrap().code,"CANCELLED");
        assert!(routes.list().ok().unwrap()["routes"].as_array().unwrap().iter().all(|route| route["selected"] == false));
    }

    #[test]
    fn forbidden_decision_is_permission_denied_without_an_original_file_bypass() {
        // PX-06.E1 decision-refused：403 只报权限拒绝，不换线路、不拿原文件 URL 兜底。
        assert_eq!(Failure::Forbidden.code(), "PERMISSION_DENIED");
        let error = Failure::Forbidden.into_error();
        assert_eq!(error.code, "PERMISSION_DENIED");
        assert_eq!(serde_json::to_value(&error).unwrap()["retryable"], json!(false));
        assert!(Failure::Forbidden.stops_fallback());
    }
}
