use std::io::Read;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use ed25519_dalek::{Signer, SigningKey};
use reqwest::blocking::{Client, RequestBuilder};
use reqwest::header::{HeaderValue, ACCEPT, RETRY_AFTER};
use reqwest::redirect::Policy;
use serde::{de::DeserializeOwned, Deserialize};
use serde_json::{json, Map, Value};
use time::{format_description::well_known::Rfc3339, OffsetDateTime};
use url::{form_urlencoded, Url};

use super::error::ApiError;

const CLIENTS: &str = "https://clients.plex.tv";
const ACCOUNT: &str = "https://plex.tv/api/v2/user";
const MAX_JSON: u64 = 256 * 1024;

// https://developer.plex.tv/pms/#section/Authenticating-with-Plex
//
// Clone：登录会话在锁内只复制凭据、锁外做网络 I/O（见 login 的锁纪律），
// 复制出来的临时密钥只活在一次轮询里。
#[derive(Clone)]
pub(crate) struct DeviceKey {
    client_id: String,
    key_id: String,
    signing: SigningKey,
}

impl DeviceKey {
    pub(crate) fn generate(client_id: String, key_id: String) -> Result<Self, ApiError> {
        let mut signing = [0u8; 32];
        getrandom::fill(&mut signing).map_err(|_| ApiError::internal())?;
        let key = SigningKey::from_bytes(&signing);
        zeroize::Zeroize::zeroize(&mut signing);
        Ok(Self { client_id, key_id, signing: key })
    }

    pub(crate) fn load(secret: &Map<String, Value>) -> Result<Self, ApiError> {
        let field = |name: &str| secret.get(name).and_then(Value::as_str).filter(|value| !value.is_empty());
        let client_id = field("client_id").filter(|v| valid_header(v)).ok_or_else(needs_auth)?;
        let key_id = field("key_id").filter(|v| valid_header(v)).ok_or_else(needs_auth)?;
        let mut bytes = [0u8; 32];
        let encoded = field("ed25519_key").ok_or_else(needs_auth)?;
        let size = URL_SAFE_NO_PAD.decode_slice(encoded, &mut bytes);
        let key = if size == Ok(32) { Some(SigningKey::from_bytes(&bytes)) } else { None };
        zeroize::Zeroize::zeroize(&mut bytes);
        Ok(Self { client_id: client_id.into(), key_id: key_id.into(), signing: key.ok_or_else(needs_auth)? })
    }

    pub(crate) fn secret(&self) -> Map<String, Value> {
        [
            ("client_id".to_owned(), json!(self.client_id)),
            ("key_id".to_owned(), json!(self.key_id)),
            ("ed25519_key".to_owned(), json!(URL_SAFE_NO_PAD.encode(self.signing.as_bytes()))),
        ].into_iter().collect()
    }

    pub(crate) fn client_id(&self) -> &str {
        &self.client_id
    }

    fn jwt(&self, nonce: Option<&str>, now: u64) -> Result<String, ApiError> {
        let header = json!({"kid":self.key_id,"alg":"EdDSA","typ":"JWT"});
        let mut payload = json!({"aud":"plex.tv","iss":self.client_id,"iat":now,"exp":now + 60});
        if let Some(nonce) = nonce {
            payload["nonce"] = json!(nonce);
            payload["scope"] = json!("friendly_name");
        }
        let encode = |value: &Value| serde_json::to_vec(value).map(|v| URL_SAFE_NO_PAD.encode(v)).map_err(|_| ApiError::internal());
        let contents = format!("{}.{}", encode(&header)?, encode(&payload)?);
        let signature = self.signing.sign(contents.as_bytes());
        Ok(format!("{contents}.{}", URL_SAFE_NO_PAD.encode(signature.to_bytes())))
    }
}

#[derive(Clone)]
pub(crate) struct Pin {
    pub(crate) id: u64,
    pub(crate) auth_url: Url,
    pub(crate) expires_at_ms: u64,
}

#[derive(Clone, Deserialize)]
pub(crate) struct Account {
    #[serde(default)]
    uuid: Option<String>,
    #[serde(default)]
    id: Option<u64>,
    title: Option<String>,
    #[serde(rename = "friendlyName")]
    friendly_name: Option<String>,
    username: Option<String>,
}

impl Account {
    pub(crate) fn principal(&self) -> Result<String, ApiError> {
        if let Some(uuid) = self.uuid.as_ref().filter(|id| !id.is_empty() && id.len() <= 512) {
            return Ok(uuid.clone());
        }
        self.id.filter(|id| *id > 0).map(|id| id.to_string()).ok_or_else(invalid_response)
    }

    pub(crate) fn name(&self) -> Option<&str> {
        [self.title.as_deref(), self.friendly_name.as_deref(), self.username.as_deref()]
            .into_iter().flatten()
            .find(|name| !name.is_empty() && name.chars().take(121).count() <= 120)
    }
}

pub(crate) enum AuthError {
    Failure(ApiError),
    RateLimited(Duration),
    Reauthenticate,
    Expired,
}

impl From<ApiError> for AuthError {
    fn from(value: ApiError) -> Self { Self::Failure(value) }
}

/// 登录链路的传输边界。`Http` 是唯一实现；测试注入假实现跑完整流程
/// （见 login 的测试）。`resources` 单独返回 [`ApiError`]：资源发现的错误
/// （超时 / 鉴权过期）要原样给界面，不参与 [`AuthError`] 的分类。
pub(crate) trait Transport: Send + Sync {
    fn pin(&self, device: &DeviceKey, name: &str) -> Result<Pin, AuthError>;
    fn poll(&self, device: &DeviceKey, id: u64) -> Result<Option<String>, AuthError>;
    fn account(&self, device: &DeviceKey, token: &str) -> Result<Account, AuthError>;
    fn refresh(&self, device: &DeviceKey) -> Result<String, AuthError>;
    /// 授权成功后列出该账号可见的服务器（资源发现）。
    fn resources(&self, client_id: &str, token: &str) -> Result<super::discovery::Resources, ApiError>;
}

pub(crate) struct Http(Client);

impl Http {
    pub(crate) fn new() -> Result<Self, ApiError> {
        Client::builder().connect_timeout(Duration::from_secs(5)).timeout(Duration::from_secs(15))
            .redirect(Policy::none()).build().map(Self).map_err(|_| ApiError::internal())
    }

    fn headers(request: RequestBuilder, device: &DeviceKey) -> RequestBuilder {
        request.header(ACCEPT, "application/json")
            .header("X-Plex-Client-Identifier", device.client_id())
            .header("X-Plex-Product", "DVPlayer")
            .header("X-Plex-Version", env!("CARGO_PKG_VERSION"))
            .header("X-Plex-Platform", platform())
    }
}

impl Transport for Http {
    fn pin(&self, device: &DeviceKey, name: &str) -> Result<Pin, AuthError> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Reply { id: u64, code: String, expires_at: Option<String>, expires_in: Option<u64> }
        let header = HeaderValue::from_bytes(name.as_bytes()).map_err(|_| ApiError::invalid("payload.device_name"))?;
        let request = Self::headers(self.0.post(format!("{CLIENTS}/api/v2/pins")), device)
            .header("X-Plex-Device-Name", header)
            .json(&json!({"strong":true,"jwk":{
                "kty":"OKP","crv":"Ed25519","x":URL_SAFE_NO_PAD.encode(device.signing.verifying_key().as_bytes()),
                "kid":device.key_id,"alg":"EdDSA"
            }}));
        let reply: Reply = fetch(request)?;
        if reply.id == 0 || reply.code.is_empty() || reply.code.len() > 256 || reply.code.chars().any(char::is_control) {
            return Err(invalid_response().into());
        }
        let now = now_ms()?;
        let expires_at_ms = match (reply.expires_at, reply.expires_in) {
            (Some(remote), _) => {
                OffsetDateTime::parse(&remote, &Rfc3339).ok()
                    .and_then(|date| u64::try_from(date.unix_timestamp_nanos() / 1_000_000).ok())
                    .ok_or_else(invalid_response)?
            }
            (None, Some(seconds)) => now.saturating_add(seconds.saturating_mul(1000)),
            (None, None) => now + 300_000,
        };
        if expires_at_ms <= now { return Err(AuthError::Expired); }
        let fragment = form_urlencoded::Serializer::new(String::new())
            .append_pair("clientID", device.client_id()).append_pair("code", &reply.code)
            .append_pair("context[device][product]", "DVPlayer").finish();
        let mut auth_url = Url::parse("https://app.plex.tv/auth").map_err(|_| ApiError::internal())?;
        auth_url.set_fragment(Some(&format!("?{fragment}")));
        Ok(Pin { id: reply.id, auth_url, expires_at_ms })
    }

    fn poll(&self, device: &DeviceKey, id: u64) -> Result<Option<String>, AuthError> {
        #[derive(Deserialize)]
        struct Reply { #[serde(rename = "authToken")] auth_token: Option<String> }
        let jwt = device.jwt(None, now_ms()? / 1000)?;
        let response = fetch::<Reply>(Self::headers(self.0.get(format!("{CLIENTS}/api/v2/pins/{id}")), device)
            .query(&[("deviceJWT", jwt)]));
        match response {
            Ok(reply) => reply.auth_token.map(check_token).transpose(),
            Err(AuthError::Expired) => Err(AuthError::Expired),
            Err(error) => Err(error),
        }
    }

    fn account(&self, device: &DeviceKey, token: &str) -> Result<Account, AuthError> {
        let mut header = HeaderValue::from_str(token).map_err(|_| invalid_response())?;
        header.set_sensitive(true);
        let account: Account = fetch(Self::headers(self.0.get(ACCOUNT), device).header("X-Plex-Token", header))?;
        account.principal()?;
        Ok(account)
    }

    fn refresh(&self, device: &DeviceKey) -> Result<String, AuthError> {
        #[derive(Deserialize)]
        struct Nonce { nonce: String }
        #[derive(Deserialize)]
        struct Reply { auth_token: String }
        let nonce: Nonce = fetch(Self::headers(self.0.get(format!("{CLIENTS}/api/v2/auth/nonce")), device))?;
        if nonce.nonce.is_empty() || nonce.nonce.len() > 512 || nonce.nonce.chars().any(char::is_control) {
            return Err(invalid_response().into());
        }
        let jwt = device.jwt(Some(&nonce.nonce), now_ms()? / 1000)?;
        let reply: Reply = fetch(Self::headers(self.0.post(format!("{CLIENTS}/api/v2/auth/token")), device)
            .json(&json!({"jwt":jwt})))?;
        check_token(reply.auth_token)
    }

    fn resources(&self, client_id: &str, token: &str) -> Result<super::discovery::Resources, ApiError> {
        super::discovery::load(client_id, token)
    }
}

pub(crate) fn now_ms() -> Result<u64, ApiError> {
    SystemTime::now().duration_since(UNIX_EPOCH).ok()
        .and_then(|value| u64::try_from(value.as_millis()).ok()).ok_or_else(ApiError::internal)
}

fn platform() -> &'static str {
    if cfg!(target_os = "macos") { "macOS" }
    else if cfg!(target_os = "windows") { "Windows" }
    else if cfg!(target_os = "android") { "Android" }
    else { std::env::consts::OS }
}

fn check_token(token: String) -> Result<String, AuthError> {
    if token.is_empty() || token.len() > 8192 || HeaderValue::from_str(&token).is_err() {
        return Err(invalid_response().into());
    }
    Ok(token)
}

fn fetch<T: DeserializeOwned>(request: RequestBuilder) -> Result<T, AuthError> {
    let response = request.send().map_err(|error| {
        if error.is_timeout() { ApiError::new("TIMEOUT", "Plex authentication timed out").retryable() }
        else { ApiError::new("NETWORK_UNAVAILABLE", "Plex authentication could not connect").retryable() }
    })?;
    match response.status().as_u16() {
        200..=299 => {}
        401 | 403 | 422 | 498 => return Err(AuthError::Reauthenticate),
        404 | 410 => return Err(AuthError::Expired),
        429 => {
            let delay = response.headers().get(RETRY_AFTER).and_then(|v| v.to_str().ok())
                .and_then(|value| value.parse::<u64>().ok()).unwrap_or(2).clamp(1, 3600);
            return Err(AuthError::RateLimited(Duration::from_secs(delay)));
        }
        500..=599 => return Err(ApiError::new("NETWORK_UNAVAILABLE", "Plex authentication service is unavailable").retryable().into()),
        _ => return Err(invalid_response().into()),
    }
    let mut bytes = Vec::new();
    response.take(MAX_JSON + 1).read_to_end(&mut bytes).map_err(|_| invalid_response())?;
    if bytes.len() as u64 > MAX_JSON { return Err(invalid_response().into()); }
    serde_json::from_slice(&bytes).map_err(|_| invalid_response().into())
}

fn valid_header(value: &str) -> bool {
    value.len() <= 128 && HeaderValue::from_str(value).is_ok()
}

fn invalid_response() -> ApiError {
    ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned an invalid authentication response")
}

fn needs_auth() -> ApiError {
    ApiError::new("NEEDS_AUTH", "Plex device credentials must be restored or recreated")
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::Signature;

    #[test]
    fn signs_device_jwt_with_second_units_and_recoverable_identity() {
        let device = DeviceKey::generate("fixture-client".into(), "fixture-kid".into()).ok().unwrap();
        let restored = DeviceKey::load(&device.secret()).ok().unwrap();
        let jwt = restored.jwt(Some("fixture-nonce"), 1_800_000_000).ok().unwrap();
        let parts: Vec<_> = jwt.split('.').collect();
        assert_eq!(parts.len(), 3);
        let header: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[0]).unwrap()).unwrap();
        let claims: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[1]).unwrap()).unwrap();
        assert_eq!(header, json!({"alg":"EdDSA","kid":"fixture-kid","typ":"JWT"}));
        assert_eq!(claims["aud"], "plex.tv");
        assert_eq!(claims["iss"], "fixture-client");
        assert_eq!(claims["nonce"], "fixture-nonce");
        assert_eq!(claims["exp"], 1_800_000_060u64);
        let signature = Signature::from_slice(&URL_SAFE_NO_PAD.decode(parts[2]).unwrap()).unwrap();
        device.signing.verifying_key().verify_strict(format!("{}.{}", parts[0], parts[1]).as_bytes(), &signature).unwrap();
    }
}
