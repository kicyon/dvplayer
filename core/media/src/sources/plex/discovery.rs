use std::collections::BTreeMap;
use std::io::Read;
use std::time::Duration;

use reqwest::blocking::Client;
use reqwest::header::{HeaderValue, ACCEPT};
use reqwest::redirect::Policy;
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use url::Url;

use super::error::ApiError;

const RESOURCES_URL: &str = "https://clients.plex.tv/api/v2/resources";
const MAX_RESPONSE: u64 = 4 * 1024 * 1024;

#[derive(Clone)]
pub(crate) struct Candidate {
    pub id: String,
    uri: Url,
    pub local: bool,
    pub relay: bool,
    pub ipv6: bool,
    manual: bool,
}

impl Candidate {
    fn new(server: &str, entry: Connection) -> Option<Self> {
        let mut uri = Url::parse(&entry.uri).ok()?;
        if !matches!(uri.scheme(), "http" | "https") || uri.host().is_none()
            || !uri.username().is_empty() || uri.password().is_some() || uri.fragment().is_some()
            || entry.protocol.as_deref().is_some_and(|protocol| protocol != uri.scheme())
        {
            return None;
        }
        let path = uri.path().trim_end_matches('/');
        if path.len() != uri.path().len() {
            let path = path.to_owned();
            uri.set_path(&path);
        }
        let mut display = uri.clone();
        display.set_query(None);
        Some(Self {
            id: stable_id("route", server, display.as_str()),
            ipv6: entry.ipv6 || matches!(uri.host(), Some(url::Host::Ipv6(_))),
            uri, local: entry.local, relay: entry.relay,
            manual: false,
        })
    }

    /// 由 `address`（裸 IP / 主机名）+ `port` 直接拼一条明文直连线路。
    ///
    /// 端口缺省用 Plex 的 32400。只接受不带路径/凭据的主机名或 IP 字面量。
    fn literal(server: &str, address: &str, port: Option<u16>) -> Option<Self> {
        if address.is_empty() || address.len() > 300
            || address.chars().any(|c| c.is_control() || c == '/' || c == '@' || c == '?')
            || address.contains(':') && !address.starts_with('[')
        {
            return None;
        }
        let port = port.unwrap_or(32400);
        let text = if address.starts_with('[') {
            format!("http://{address}:{port}")
        } else {
            format!("http://{address}:{port}")
        };
        let mut uri = Url::parse(&text).ok()?;
        if uri.host().is_none() || uri.port().is_none() { return None; }
        let path = uri.path().trim_end_matches('/');
        if path.len() != uri.path().len() {
            let path = path.to_owned();
            uri.set_path(&path);
        }
        Some(Self {
            id: stable_id("route", server, uri.as_str()),
            ipv6: matches!(uri.host(), Some(url::Host::Ipv6(_))),
            uri, local: true, relay: false, manual: false,
        })
    }

    pub(crate) fn manual(server: &str, address: &str) -> Result<Self, ApiError> {
        if address.len() > 2048 || address.contains(['?', '#', '\\']) || address.chars().any(char::is_control) {
            return Err(ApiError::invalid("payload.manual_uris"));
        }
        let mut route = Self::new(server, Connection { uri:address.into(), protocol:None, address:None, port:None, local:false, relay:false, ipv6:false })
            .ok_or_else(|| ApiError::invalid("payload.manual_uris"))?;
        route.manual = true;
        Ok(route)
    }

    pub(crate) fn public(&self) -> Value {
        let mut endpoint = self.uri.clone();
        endpoint.set_query(None);
        json!({"route_id":self.id,"uri":endpoint.as_str(),"local":self.local,"relay":self.relay,
               "ipv6":self.ipv6,"protocol":self.uri.scheme(),"origin":if self.manual { "manual" } else { "discovered" }})
    }

    pub(crate) fn secure(&self) -> bool { self.uri.scheme() == "https" }

    /// 登录选服务器时回填到「添加源」的地址（`scheme://host:port`，不带路径）。
    pub(crate) fn origin(&self) -> String {
        let mut endpoint = self.uri.clone();
        endpoint.set_path("");
        endpoint.set_query(None);
        endpoint.as_str().trim_end_matches('/').to_owned()
    }

    pub(crate) fn endpoint(&self, path: &str) -> Result<Url, ApiError> {
        if !path.starts_with('/') || path.starts_with("//") || path.contains(['\\', '#']) {
            return Err(ApiError::invalid("provider_path"));
        }
        let (path, extra) = path.split_once('?').map_or((path, None), |(path, query)| (path, Some(query)));
        if path.split('/').any(|segment| {
            let decoded = segment.replace("%2e", ".").replace("%2E", ".");
            matches!(decoded.as_str(), "." | "..")
        }) {
            return Err(ApiError::invalid("provider_path"));
        }
        let mut url = self.uri.clone();
        url.set_path(&format!("{}{path}", self.uri.path().trim_end_matches('/')));
        if let Some(extra) = extra {
            url.query_pairs_mut().extend_pairs(url::form_urlencoded::parse(extra.as_bytes()));
        }
        Ok(url)
    }
}

#[derive(Clone)]
pub(crate) struct Server {
    pub machine_id: String,
    pub name: String,
    pub routes: Vec<Candidate>,
    pub owned: bool,
    pub online: bool,
    pub https_required: bool,
    pub product_version: Option<String>,
    access_token: Option<HeaderValue>,
}

impl Server {
    pub(crate) fn token(&self) -> Option<&str> {
        self.access_token.as_ref().and_then(|header| header.to_str().ok())
    }

    pub(crate) fn public(&self) -> Value {
        json!({"machine_identifier":self.machine_id,"name":self.name,"owned":self.owned,
               "presence":self.online,"https_required":self.https_required,"product_version":self.product_version,
               "connections":self.routes.iter().map(Candidate::public).collect::<Vec<_>>()})
    }
}

pub(crate) struct Resources {
    pub servers: BTreeMap<String, Server>,
    pub warnings: usize,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Resource {
    client_identifier: String,
    name: String,
    provides: String,
    #[serde(default)]
    owned: bool,
    #[serde(default = "online_default")]
    presence: bool,
    #[serde(default)]
    https_required: bool,
    product_version: Option<String>,
    access_token: Option<String>,
    #[serde(default)]
    connections: Vec<Value>,
}

#[derive(Deserialize)]
struct Connection {
    uri: String,
    protocol: Option<String>,
    /// 仅局域网条目：明文直连用到的原始 IP 与端口（不含域名）。
    #[serde(default)]
    address: Option<String>,
    #[serde(default)]
    port: Option<u16>,
    #[serde(default)]
    local: bool,
    #[serde(default)]
    relay: bool,
    #[serde(default, rename = "IPv6", alias = "ipv6")]
    ipv6: bool,
}

fn online_default() -> bool { true }

pub(crate) fn parse(bytes: &[u8]) -> Result<Resources, ApiError> {
    let raw: Vec<Value> = serde_json::from_slice(bytes).map_err(|_| invalid())?;
    let mut servers = BTreeMap::new();
    let mut warnings = 0;
    for resource in raw {
        let Ok(resource) = serde_json::from_value::<Resource>(resource) else {
            warnings += 1;
            continue;
        };
        if !resource.provides.split(',').any(|feature| feature.trim() == "server") {
            continue;
        }
        let id = resource.client_identifier;
        if id.is_empty() || id.len() > 512 || id.chars().any(char::is_control) {
            warnings += 1;
            continue;
        }
        let mut routes: BTreeMap<String, Candidate> = BTreeMap::new();
        for connection in resource.connections {
            let parsed = serde_json::from_value::<Connection>(connection).ok();
            // 局域网条目还带 address（原始 IP:端口）。Plex 的 https 局域网
            // 线路写的是 `https://10-0-0-188.<hash>.plex.direct:32400`：一旦
            // 这个域名被 DNS 代理劫持到假地址，整条线路就不可达。用地址原样
            // 补一条直连线路，绕开域名解析，证书问题也随之消失（明文）。
            let literal = parsed.as_ref()
                .and_then(|c| c.address.as_deref().map(|address| (address, c.port)))
                .and_then(|(address, port)| Candidate::literal(&id, address, port));
            let item = parsed.and_then(|c| Candidate::new(&id, c));
            let Some(candidate) = item else { warnings += 1; continue; };
            routes.entry(candidate.id.clone()).and_modify(|old| {
                old.local |= candidate.local;
                old.relay &= candidate.relay;
                old.ipv6 |= candidate.ipv6;
                if candidate.uri.as_str() < old.uri.as_str() {
                    old.uri = candidate.uri.clone();
                }
            }).or_insert(candidate);
            if let Some(route) = literal {
                routes.entry(route.id.clone()).or_insert(route);
            }
        }
        let access_token = resource.access_token.as_deref().and_then(token_header);
        let server = Server { machine_id: id.clone(), name: resource.name, routes: routes.into_values().collect(),
            owned: resource.owned, online: resource.presence, https_required: resource.https_required,
            product_version: resource.product_version, access_token };
        if servers.contains_key(&id) {
            // Duplicate server records are ambiguous for credentials. Keep the
            // first verified association; never merge tokens by title or address.
            warnings += 1;
        } else {
            servers.insert(id, server);
        }
    }
    Ok(Resources { servers, warnings })
}

// https://developer.plex.tv/pms/ – Talking to PMS.
pub(crate) fn load(client_id: &str, token: &str) -> Result<Resources, ApiError> {
    let token = token_header(token).ok_or_else(invalid)?;
    let client = Client::builder().connect_timeout(Duration::from_secs(5)).timeout(Duration::from_secs(15))
        .redirect(Policy::none()).build().map_err(|_| ApiError::internal())?;
    let response = client.get(RESOURCES_URL)
        .query(&[("includeHttps", 1), ("includeRelay", 1), ("includeIPv6", 1)])
        .header(ACCEPT, "application/json").header("X-Plex-Product", "DVPlayer")
        .header("X-Plex-Version", env!("CARGO_PKG_VERSION"))
        .header("X-Plex-Client-Identifier", client_id).header("X-Plex-Token", token)
        .send().map_err(|error| if error.is_timeout() {
            ApiError::new("TIMEOUT", "Plex resource discovery timed out").retryable()
        } else { ApiError::new("NETWORK_UNAVAILABLE", "Could not contact Plex resource discovery").retryable() })?;
    match response.status().as_u16() {
        200 => {}
        401 | 498 => return Err(ApiError::new("NEEDS_AUTH", "Plex account authorization expired")),
        403 => return Err(ApiError::new("PERMISSION_DENIED", "Plex denied discovery for this account")),
        429 => return Err(ApiError::new("RATE_LIMITED", "Plex resource discovery is rate limited")),
        503 => return Err(ApiError::new("NETWORK_UNAVAILABLE", "Plex resource discovery is unavailable").retryable()),
        _ => return Err(invalid()),
    }
    let mut body = Vec::new();
    response.take(MAX_RESPONSE + 1).read_to_end(&mut body).map_err(|_| invalid())?;
    if body.len() as u64 > MAX_RESPONSE { return Err(invalid()); }
    parse(&body)
}

pub(crate) fn stable_id(category: &str, owner: &str, id: &str) -> String {
    let mut hash = Sha256::new();
    hash.update(owner.as_bytes());
    hash.update([0]);
    hash.update(id.as_bytes());
    format!("{category}-{:x}", hash.finalize())
}

pub(crate) fn token_header(token: &str) -> Option<HeaderValue> {
    if token.is_empty() || token.len() > 8192 { return None; }
    let mut header = HeaderValue::from_str(token).ok()?;
    header.set_sensitive(true);
    Some(header)
}

fn invalid() -> ApiError {
    ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned invalid resource data")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lan_address_yields_a_literal_route_that_bypasses_plex_direct() {
        // Plex 的局域网 https 线路写的是 plex.direct 域名；DNS 被代理劫持时
        // 这条线路整条不可达，但同一记录里的 address/port 仍指向真实服务器。
        let documents = json!([
            {"clientIdentifier":"srv","name":"MiniServer","provides":"server","owned":true,
             "accessToken":"TEST_ONLY_TOKEN","connections":[
                {"uri":"https://10-0-0-188.abc.plex.direct:32400","address":"10.0.0.188","port":32400,
                 "local":true,"protocol":"https"},
                {"uri":"https://relay.example.invalid","relay":true,"protocol":"https"}
            ]}
        ]).to_string();
        let servers = parse(documents.as_bytes()).ok().unwrap().servers;
        let server = servers.get("srv").unwrap();
        let literal = server.routes.iter()
            .find(|route| route.endpoint("/").ok().unwrap().host_str() == Some("10.0.0.188"))
            .expect("address 必须派生出一条直连线路");
        assert!(!literal.secure(), "直连线路应是明文，避免证书域名不匹配");
        assert!(literal.local);
        assert_eq!(literal.endpoint("/identity").ok().unwrap().as_str(), "http://10.0.0.188:32400/identity");
        // 原域名线路仍在（用户可能修好 DNS，或 Plex 给出可验证证书）。
        assert!(server.routes.iter().any(|route| route.secure()));
    }

    #[test]
    fn normalizes_connections_without_dropping_shared_offline_servers_or_exposing_tokens() {
        let mut connections = vec![
            json!({"uri":"https://LOCAL.EXAMPLE.invalid:443/","local":true}),
            json!({"uri":"https://local.example.invalid","local":true}),
            json!({"uri":"http://192.0.2.5:32400","local":true}),
            json!({"uri":"https://wan.example.invalid/plex?token=TEST_ONLY_QUERY"}),
            json!({"uri":"https://relay.example.invalid","relay":true}),
            json!({"uri":"https://[2001:db8::1]:32400"}),
            json!({"uri":"file:///not-approved"}),
        ];
        let documents = |routes: &[Value]| json!([
            {"clientIdentifier":"a","name":"Local","provides":"server,client","owned":true,
                "accessToken":"TEST_ONLY_SERVER","connections":routes},
            {"clientIdentifier":"b","name":"Shared","provides":"server","owned":false,"presence":false,"connections":[]},
            {"clientIdentifier":"c","name":"Player","provides":"player"}
        ]).to_string();
        let first = parse(documents(&connections).as_bytes()).ok().unwrap();
        connections.reverse();
        let reversed = parse(documents(&connections).as_bytes()).ok().unwrap();
        assert_eq!(first.servers.len(), 2);
        assert!(!first.servers["b"].online);
        assert!(!first.servers["b"].owned);
        let server = &first.servers["a"];
        assert_eq!(first.warnings, 1);
        assert_eq!(server.routes.len(), 5);
        assert_eq!(server.public(), reversed.servers["a"].public());
        assert!(!server.public().to_string().contains("TEST_ONLY"));
        let proxy = server.routes.iter().find(|candidate| candidate.uri.host_str() == Some("wan.example.invalid")).unwrap();
        let request = proxy.endpoint("/library/metadata/10").ok().unwrap();
        assert_eq!(request.path(), "/plex/library/metadata/10");
        assert!(proxy.endpoint("//other.example.invalid").is_err());
    }
}
