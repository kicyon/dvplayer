//! 已有 DVPlayer 单文件 JS 源的宿主适配。
//!
//! 契约（参考 `docs/architecture.md`）：
//! `dvplayer.registerSource({schema:1,id,name,version,publisher,capabilities,libraries,list,search,detail,children,play,media})`；
//! 方法收到 `env.settings` 与请求对象；`http.request` 为 Promise，二进制走 Base64；
//! 存储按实例隔离；`media.playlist/media.request` 仅在有动态清单/分片时使用。

use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use serde_json::{json, Map, Value};

use crate::custom::codec;
use crate::custom::js::{JsInstance, NORMAL_TIMEOUT, PLAY_TIMEOUT, PROBE_TIMEOUT};
use crate::custom::net::{self, CancelToken, NetworkPolicy};
use crate::custom::protocol::{self, Method};
use crate::custom::store::{
    AssetManifest, FieldOption, InstanceState, ItemMeta, Permissions, SettingsField,
};
use crate::error::{MediaError, Result};
use crate::models::{
    FilterDefinition, FilterOption, HomeFeed, HomeSection, HttpHeader, ImageSource, ListQuery,
    LiveProgramme, MediaDetail, MediaItem, MediaKind, MediaLibrary, Paged, PlaySource,
};

pub const MAX_LIBRARIES: usize = 64;
pub const MAX_ITEMS_PER_PAGE: usize = 500;
pub const MAX_STREAMS: usize = 16;
pub(crate) const MAX_OPTIONS: usize = 200;
pub(crate) const MAX_GROUPS: usize = 64;
pub(crate) const MAX_EPISODES: usize = 5000;
const MAX_PROGRAMMES: usize = 1000;

#[derive(Clone)]
pub struct DvPlayerDefinition {
    pub schema: i64,
    pub revision: i64,
    pub id: String,
    pub name: String,
    pub version: String,
    pub publisher: String,
    pub description: String,
    pub features: Vec<String>,
    pub permissions: Permissions,
    pub capabilities: Vec<String>,
    pub unsupported: Vec<String>,
    pub settings_fields: Vec<SettingsField>,
    pub has_home: bool,
    pub has_filters: bool,
    pub has_image: bool,
    pub has_libraries: bool,
    pub has_list: bool,
    pub has_search: bool,
    pub has_detail: bool,
    pub has_children: bool,
    pub has_play: bool,
    pub has_media_playlist: bool,
    pub has_media_request: bool,
    pub has_programmes: bool,
    pub has_resolve_meta: bool,
}

impl std::fmt::Debug for DvPlayerDefinition {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DvPlayerDefinition")
            .field("id", &self.id)
            .field("name", &self.name)
            .field("capabilities", &self.capabilities)
            .field("unsupported", &self.unsupported)
            .finish()
    }
}

impl DvPlayerDefinition {
    /// Unknown versions and missing required capabilities may be previewed, never executed.
    pub fn ensure_supported(&self) -> Result<()> {
        let blocked = (self.schema != 1 && self.schema != protocol::SCHEMA_V2)
            || (self.schema == protocol::SCHEMA_V2
                && (self.revision < 1
                    || self.revision > protocol::REVISION_V2
                    || !self.permissions.required_unsupported.is_empty()));
        if blocked {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "自定义源协议版本或必需能力不受支持".into(),
                retryable: false,
            });
        }
        Ok(())
    }
}

fn string_array(value: Option<&Value>, field: &str, max: usize) -> Result<Vec<String>> {
    let array = value
        .and_then(Value::as_array)
        .ok_or_else(|| def_error(&format!("DVPlayer 定义 {field} 必须是数组")))?;
    if array.len() > max {
        return Err(def_error(&format!("DVPlayer 定义 {field} 过多")));
    }
    let mut out = Vec::new();
    for item in array {
        let text = item
            .as_str()
            .filter(|text| !text.is_empty() && text.len() <= 256)
            .ok_or_else(|| def_error(&format!("DVPlayer 定义 {field} 包含无效字符串")))?;
        if !out.iter().any(|existing| existing == text) {
            out.push(text.to_string());
        }
    }
    Ok(out)
}

fn parse_host_list(value: Option<&Value>, field: &str) -> Result<Vec<String>> {
    let mut out = Vec::new();
    for raw in string_array(value, field, 512)? {
        if raw.contains("://") || raw.contains('/') || raw.contains('@') || raw.contains(':') {
            return Err(def_error(&format!("DVPlayer 定义 {field} 必须是域名")));
        }
        let (wildcard, bare) = raw
            .strip_prefix("*.")
            .map(|suffix| (true, suffix))
            .unwrap_or((false, raw.as_str()));
        if bare.is_empty() || bare.contains('*') {
            return Err(def_error(&format!("DVPlayer 定义 {field} 包含无效通配符")));
        }
        let normalized = net::normalize_host(bare);
        if normalized.is_empty() || normalized.len() > 255 {
            return Err(def_error(&format!("DVPlayer 定义 {field} 包含无效域名")));
        }
        let host = if wildcard { format!("*.{normalized}") } else { normalized };
        if !out.contains(&host) {
            out.push(host);
        }
    }
    Ok(out)
}

fn parse_capability_list(
    value: Option<&Value>,
    field: &str,
    optional: bool,
    capabilities: &mut Vec<String>,
    optional_capabilities: &mut Vec<String>,
    unsupported: &mut Vec<String>,
    required_unsupported: &mut Vec<String>,
) -> Result<()> {
    for capability in string_array(value, field, 32)? {
        if !matches!(capability.as_str(), "http" | "crypto" | "storage" | "media" | "html" | "live" | "cenc-mp4" | "cenc-dash") {
            let message = format!("未识别的能力：{}", capability.chars().take(64).collect::<String>());
            unsupported.push(message.clone());
            if !optional {
                required_unsupported.push(message);
            }
            continue;
        }
        let target = if optional { &mut *optional_capabilities } else { &mut *capabilities };
        if !target.contains(&capability) {
            target.push(capability);
        }
    }
    Ok(())
}

fn parse_integer_field(obj: &Map<String, Value>, key: &str, default: i64) -> Result<i64> {
    match obj.get(key) {
        None => Ok(default),
        Some(Value::Number(number)) => number
            .as_i64()
            .ok_or_else(|| def_error(&format!("DVPlayer 定义 {key} 必须是整数"))),
        Some(_) => Err(def_error(&format!("DVPlayer 定义 {key} 必须是整数"))),
    }
}

pub fn parse_definition(def: &Value) -> Result<DvPlayerDefinition> {
    let obj = def.as_object().ok_or_else(|| def_error("DVPlayer 源定义不是对象"))?;
    // 缺失字段按旧协议默认值处理；显式类型错误不能静默降级。
    let schema = parse_integer_field(obj, "schema", 1)?;
    let revision = parse_integer_field(obj, "revision", 1)?;
    let id = required_text(obj.get("id"), "id")?;
    let name = required_text(obj.get("name"), "name")?;
    let version = obj.get("version").and_then(codec::scalar_to_string).unwrap_or_else(|| "0".into());
    let publisher = obj.get("publisher").and_then(Value::as_str).unwrap_or("").chars().take(128).collect::<String>();
    let description = obj.get("description").and_then(Value::as_str).unwrap_or("").chars().take(512).collect::<String>();
    if id.len() > 128 || name.len() > 128 || version.len() > 64 {
        return Err(def_error("DVPlayer 定义字段过长"));
    }

    let mut capabilities = Vec::new();
    let mut optional_capabilities = Vec::new();
    let mut unsupported = Vec::new();
    let mut required_unsupported = Vec::new();
    if let Some(list) = obj.get("capabilities") {
        parse_capability_list(
            Some(list),
            "capabilities",
            false,
            &mut capabilities,
            &mut optional_capabilities,
            &mut unsupported,
            &mut required_unsupported,
        )?;
    }
    let mut permissions = Permissions::default();
    let declared_features = if schema == protocol::SCHEMA_V2 {
        let permission_obj = obj
            .get("permissions")
            .and_then(Value::as_object)
            .ok_or_else(|| def_error("DVPlayer v2 定义必须提供 permissions 对象"))?;
        permissions.domains = parse_host_list(permission_obj.get("domains"), "permissions.domains")?;
        permissions.media_domains = parse_host_list(permission_obj.get("mediaDomains"), "permissions.mediaDomains")?;
        permissions.image_domains = parse_host_list(permission_obj.get("imageDomains"), "permissions.imageDomains")?;
        parse_capability_list(
            permission_obj.get("capabilities"),
            "permissions.capabilities",
            false,
            &mut capabilities,
            &mut optional_capabilities,
            &mut unsupported,
            &mut required_unsupported,
        )?;
        if let Some(optional) = permission_obj.get("optionalCapabilities") {
            parse_capability_list(
                Some(optional),
                "permissions.optionalCapabilities",
                true,
                &mut capabilities,
                &mut optional_capabilities,
                &mut unsupported,
                &mut required_unsupported,
            )?;
        }
        permissions.http = match permission_obj.get("http") {
            None => false,
            Some(Value::Bool(value)) => *value,
            Some(_) => return Err(def_error("permissions.http 必须是布尔值")),
        };
        let features = string_array(obj.get("features"), "features", 32)?;
        if features.is_empty() {
            return Err(def_error("DVPlayer v2 定义的 features 不能为空"));
        }
        features
    } else {
        Vec::new()
    };
    if capabilities.iter().any(|c| c == "cenc-mp4" || c == "cenc-dash") {
        unsupported.push("CENC（cenc-mp4 / cenc-dash）：仅支持源提供 ClearKey 的单密钥媒体".into());
    }
    let has_home = is_fn(obj.get("home"));
    let has_filters = is_fn(obj.get("filters"));
    let has_image = is_fn(obj.get("image"));
    let has_libraries = is_fn(obj.get("libraries"));
    let has_list = is_fn(obj.get("list"));
    let has_detail = is_fn(obj.get("detail"));
    let has_play = is_fn(obj.get("play"));
    let has_search = is_fn(obj.get("search"));
    let has_children = is_fn(obj.get("children"));
    if schema == protocol::SCHEMA_V2 {
        if !has_play || !(has_libraries || has_home || has_list) {
            return Err(def_error("DVPlayer v2 定义必须提供 play，以及 libraries / home / list 之一"));
        }
    } else if schema == 1 && (!has_libraries || !has_list || !has_detail || !has_play) {
        return Err(def_error("DVPlayer 定义必须提供 libraries / list / detail / play"));
    } else if schema != 1 && schema != protocol::SCHEMA_V2 {
        let message = format!("不支持的协议主版本：{schema}");
        unsupported.push(message.clone());
        required_unsupported.push(message);
    }
    if schema == protocol::SCHEMA_V2 && revision > protocol::REVISION_V2 {
        let message = format!("不支持的协议修订版本：{revision}");
        unsupported.push(message.clone());
        required_unsupported.push(message);
    }
    if !has_search {
        unsupported.push("脚本未实现 search，搜索不可用".into());
    }
    if !has_children {
        unsupported.push("脚本未实现 children，分集不可用".into());
    }
    let has_programmes = is_fn(obj.get("programmes"));
    let has_resolve_meta = is_fn(obj.get("resolveMeta"));
    let (has_media_playlist, has_media_request) = match obj.get("media") {
        Some(media) => {
            let playlist = is_fn(media.get("playlist"));
            let request = is_fn(media.get("request"));
            (playlist, request)
        }
        None => (false, false),
    };
    if has_media_playlist != has_media_request && (has_media_playlist || has_media_request) {
        unsupported.push("media.playlist 与 media.request 需要成对提供".into());
    }
    let mut features = Vec::new();
    if schema == protocol::SCHEMA_V2 {
        for feature in declared_features {
            let implemented = match feature.as_str() {
                "home" => Some(has_home),
                "libraries" => Some(has_libraries),
                "filters" => Some(has_filters),
                "list" => Some(has_list),
                "search" => Some(has_search),
                "detail" => Some(has_detail),
                "children" => Some(has_children),
                "play" => Some(has_play),
                "programmes" => Some(has_programmes),
                "resolveMeta" => Some(has_resolve_meta),
                "image" => Some(has_image),
                "media" => Some(has_media_playlist && has_media_request),
                _ => None,
            };
            match implemented {
                Some(true) => features.push(feature),
                Some(false) => {
                    let message = format!("声明的功能未实现：{feature}");
                    unsupported.push(message.clone());
                    required_unsupported.push(message);
                }
                None => {
                    let message = format!("未识别的功能：{feature}");
                    unsupported.push(message.clone());
                    required_unsupported.push(message);
                }
            }
        }
    }
    let settings_fields = if let Some(settings) = obj.get("settings") {
        let fields = settings.get("fields").cloned().unwrap_or(Value::Null);
        parse_settings_fields(&fields)?
    } else {
        Vec::new()
    };
    permissions.capabilities = capabilities.clone();
    permissions.optional_capabilities = optional_capabilities.clone();
    permissions.unsupported = unsupported.clone();
    permissions.required_unsupported = required_unsupported.clone();
    Ok(DvPlayerDefinition {
        schema,
        revision,
        id,
        name,
        version,
        publisher,
        description,
        features,
        permissions,
        capabilities,
        unsupported,
        settings_fields,
        has_home,
        has_filters,
        has_image,
        has_libraries,
        has_list,
        has_search,
        has_detail,
        has_children,
        has_play,
        has_media_playlist,
        has_media_request,
        has_programmes,
        has_resolve_meta,
    })
}

pub(crate) fn parse_settings_fields(value: &Value) -> Result<Vec<SettingsField>> {
    let array = match value {
        Value::Null => return Ok(Vec::new()),
        Value::Array(items) => items,
        _ => return Err(def_error("settings.fields 必须是数组")),
    };
    if array.len() > 32 {
        return Err(def_error("settings.fields 过多"));
    }
    let mut fields = Vec::new();
    let mut seen = std::collections::BTreeSet::new();
    for item in array {
        let obj = item.as_object().ok_or_else(|| def_error("settings.fields 条目必须是对象"))?;
        let key = obj.get("key").and_then(Value::as_str).unwrap_or("").trim().to_string();
        if key.is_empty()
            || key.len() > 64
            || !key.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
            || !seen.insert(key.clone())
        {
            return Err(def_error("settings.fields key 无效或重复"));
        }
        let label = obj.get("label").and_then(Value::as_str).unwrap_or(&key).trim().chars().take(80).collect::<String>();
        let kind = obj.get("type").and_then(Value::as_str).unwrap_or("text").to_string();
        if !matches!(kind.as_str(), "url" | "text" | "number" | "select" | "bool") {
            return Err(def_error("不支持的设置字段类型"));
        }
        let required = obj.get("required").and_then(Value::as_bool).unwrap_or(false);
        let help = obj.get("help").and_then(Value::as_str).unwrap_or("").chars().take(240).collect::<String>();
        let mut options = Vec::new();
        if kind == "select" {
            let list = obj.get("options").and_then(Value::as_array).cloned().unwrap_or_default();
            if list.len() > MAX_OPTIONS {
                return Err(def_error("设置选项过多"));
            }
            for option in list {
                let Some(opt) = option.as_object() else { continue };
                let value = opt.get("value").cloned().unwrap_or(Value::Null);
                if value.is_null() || codec::scalar_to_string(&value).is_none() {
                    return Err(def_error("设置选项 value 无效"));
                }
                let label = opt.get("label").and_then(Value::as_str).unwrap_or("").to_string();
                options.push(FieldOption { label, value, home: true });
            }
        }
        let default_raw = obj.get("default").cloned().unwrap_or(Value::Null);
        let default = normalize_default(&kind, default_raw, &options)?;
        let min = obj.get("min").and_then(Value::as_f64);
        let max = obj.get("max").and_then(Value::as_f64);
        let step = obj.get("step").and_then(Value::as_f64).filter(|v| *v > 0.0 && *v <= 1000.0);
        fields.push(SettingsField { key, label, kind, required, default, help, min, max, step, options });
    }
    Ok(fields)
}

fn normalize_default(kind: &str, raw: Value, options: &[FieldOption]) -> Result<Value> {
    match kind {
        "number" => match raw {
            Value::Number(n) => Ok(Value::Number(n)),
            Value::String(s) => {
                let parsed: f64 = s.trim().parse().map_err(|_| def_error("数字默认值无效"))?;
                Ok(json!(parsed))
            }
            Value::Null => Ok(Value::Null),
            _ => Err(def_error("数字默认值无效")),
        },
        "bool" => match raw {
            Value::Bool(b) => Ok(Value::Bool(b)),
            Value::Null => Ok(Value::Bool(false)),
            _ => Err(def_error("布尔默认值无效")),
        },
        "select" => {
            if raw.is_null() {
                Ok(options.first().map(|o| o.value.clone()).unwrap_or(Value::Null))
            } else if options.iter().any(|o| o.value == raw) {
                Ok(raw)
            } else if let Some(opt) = options.iter().find(|o| codec::scalar_to_string(&o.value) == codec::scalar_to_string(&raw)) {
                Ok(opt.value.clone())
            } else {
                Err(def_error("选择默认值不在选项中"))
            }
        }
        "url" | "text" => match raw {
            Value::String(s) => Ok(Value::String(s)),
            Value::Null => Ok(Value::String(String::new())),
            _ => Err(def_error("文本默认值必须是字符串")),
        },
        _ => Ok(raw),
    }
}

fn def_error(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_DEFINITION".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn is_fn(value: Option<&Value>) -> bool {
    value
        .and_then(|v| v.get("__fn"))
        .and_then(Value::as_bool)
        .unwrap_or(false)
}

fn required_text(value: Option<&Value>, name: &str) -> Result<String> {
    let text = value
        .and_then(codec::scalar_to_string)
        .ok_or_else(|| def_error(&format!("DVPlayer 定义缺少 {name}")))?;
    if text.len() > 256 {
        return Err(def_error(&format!("DVPlayer 定义 {name} 过长")));
    }
    Ok(text)
}

#[derive(Clone, Debug)]
pub struct MediaProcessor {
    pub playlist: bool,
    pub request: bool,
    pub context: Value,
}

pub struct PlayPlan {
    pub source: PlaySource,
    pub processor: Option<MediaProcessor>,
    pub manifest: Option<String>,
    pub mime: String,
    pub stream_headers: Vec<HttpHeader>,
}

mod pagination;

pub struct DvPlayerAdapter {
    pub definition: DvPlayerDefinition,
    pub script: JsInstance,
    pub manifest: AssetManifest,
    pub state: Arc<Mutex<InstanceState>>,
    pub source_id: String,
    pages: Mutex<pagination::Index>,
    pub proxy: String,
    data_dir: String,
    // 仅缓存选择器所需的短标签和标识，不保留 URL、请求头或媒体会话。
    lines: Mutex<BTreeMap<String, Vec<crate::models::ItemSource>>>,
    #[cfg(test)]
    test_loopback: bool,
}

impl DvPlayerAdapter {
    pub fn new(
        definition: DvPlayerDefinition,
        script: JsInstance,
        manifest: AssetManifest,
        state: Arc<Mutex<InstanceState>>,
        source_id: String,
        proxy: String,
        data_dir: String,
    ) -> Self {
        Self {
            definition,
            script,
            manifest,
            state,
            source_id,
            pages: Mutex::default(),
            proxy,
            data_dir,
            lines: Mutex::new(BTreeMap::new()),
            #[cfg(test)]
            test_loopback: false,
        }
    }

    pub(crate) fn flush_state(&self) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if !state.dirty {
            return;
        }
        if self.data_dir.trim().is_empty() {
            return;
        }
        if crate::custom::store::save_state(&self.data_dir, &self.source_id, &state).is_ok() {
            state.dirty = false;
        }
    }

    pub(crate) fn policy_for_proxy(&self) -> NetworkPolicy {
        self.media_policy()
    }

    fn policy_with(&self, hosts: Vec<String>, public_media_hosts: bool) -> NetworkPolicy {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        // 明文 HTTP 仍需用户在实例级别确认；v2 的域名按用途分别授权。
        let allow_http = state.allow_http_confirmed && self.manifest.permissions.http;
        let policy = NetworkPolicy::new(hosts, allow_http, self.proxy.clone());
        let policy = if public_media_hosts { policy.with_public_hosts() } else { policy };
        #[cfg(test)]
        let policy = if self.test_loopback { policy.with_loopback() } else { policy };
        policy
    }

    fn policy(&self) -> NetworkPolicy {
        self.policy_with(crate::custom::store::manifest_hosts(&self.manifest), false)
    }

    /// v1 保留动态 CDN 兼容；v2 只允许显式声明的媒体域名。
    fn media_policy(&self) -> NetworkPolicy {
        if self.definition.schema == protocol::SCHEMA_V2 {
            self.policy_with(self.manifest.permissions.media_domains.clone(), false)
        } else {
            self.policy_with(crate::custom::store::manifest_hosts(&self.manifest), true)
        }
    }

    fn image_policy(&self) -> NetworkPolicy {
        if self.definition.schema == protocol::SCHEMA_V2 {
            self.policy_with(self.manifest.permissions.image_domains.clone(), false)
        } else {
            self.media_policy()
        }
    }

    #[cfg(test)]
    pub(crate) fn allow_loopback_for_tests(mut self) -> Self {
        self.test_loopback = true;
        self
    }

    fn settings_json(&self) -> Value {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        crate::custom::store::settings_json(&state, &self.definition.settings_fields)
    }

    fn capabilities_json(&self) -> Value {
        let mut map = Map::new();
        for capability in self
            .definition
            .capabilities
            .iter()
            .chain(self.definition.permissions.optional_capabilities.iter())
        {
            map.insert(capability.clone(), Value::Bool(true));
        }
        Value::Object(map)
    }

    fn has_capability(&self, name: &str) -> bool {
        self.definition
            .capabilities
            .iter()
            .chain(self.definition.permissions.optional_capabilities.iter())
            .any(|capability| capability == name)
    }

    fn call_with_policy(&self, method: &str, req: Value, timeout: Duration, policy: NetworkPolicy) -> Result<Value> {
        self.script.call(
            method,
            req,
            self.settings_json(),
            self.capabilities_json(),
            self.definition.schema == protocol::SCHEMA_V2,
            policy,
            CancelToken::new(),
            timeout,
        )
    }

    fn protocol_policy(&self, method: Method) -> NetworkPolicy {
        match method {
            Method::Image => self.image_policy(),
            // 媒体清单回调与播放解析都可能预读媒体初始化数据，按用途授权媒体域。
            Method::Play | Method::MediaPlaylist | Method::MediaRequest => {
                let mut hosts = crate::custom::store::manifest_hosts(&self.manifest);
                if self.definition.schema == protocol::SCHEMA_V2 {
                    hosts.extend(self.manifest.permissions.media_domains.iter().cloned());
                }
                self.policy_with(hosts, self.definition.schema != protocol::SCHEMA_V2)
            }
            _ => self.policy(),
        }
    }

    /// 以稳定的协议方法名调用源脚本，返回尚未映射为客户端 DTO 的 JSON。
    /// v2 在脚本调用前后执行共享校验；v1 只做方法分派，保留存量源行为。
    pub fn call_protocol(&self, method: &str, req: Value) -> Result<Value> {
        let method = Method::parse(method).ok_or_else(|| unsupported_protocol(method))?;
        let implemented = match method {
            Method::Libraries => self.definition.has_libraries,
            Method::Home => self.definition.has_home,
            Method::Filters => self.definition.has_filters,
            Method::List => self.definition.has_list,
            Method::Search => self.definition.has_search,
            Method::Detail => self.definition.has_detail,
            Method::Children => self.definition.has_children,
            Method::Play => self.definition.has_play,
            Method::Programmes => self.definition.has_programmes,
            Method::ResolveMeta => self.definition.has_resolve_meta,
            Method::Image => self.definition.has_image,
            Method::MediaPlaylist => self.definition.has_media_playlist,
            Method::MediaRequest => self.definition.has_media_request,
        };
        if !implemented {
            return Err(unsupported_protocol(method.as_str()));
        }
        self.definition.ensure_supported()?;
        if self.definition.schema == protocol::SCHEMA_V2 {
            if let Some(capability) = match method {
                Method::Programmes => Some("live"),
                Method::MediaPlaylist | Method::MediaRequest => Some("media"),
                _ => None,
            } {
                if !self.has_capability(capability) {
                    return Err(MediaError::Custom {
                        code: "NOT_ALLOWED".into(),
                        message: format!("源未声明 {capability} 能力"),
                        retryable: false,
                    });
                }
            }
            protocol::validate_request(method, &req)?;
        } else if !req.is_object() {
            return Err(MediaError::Custom {
                code: "INVALID_REQUEST".into(),
                message: "协议请求必须是对象".into(),
                retryable: false,
            });
        }
        let timeout = match method {
            Method::Play => PLAY_TIMEOUT,
            Method::MediaPlaylist => PROBE_TIMEOUT,
            _ => NORMAL_TIMEOUT,
        };
        let policy = self.protocol_policy(method);
        let value = self.call_with_policy(method.as_str(), req, timeout, policy)?;
        if self.definition.schema == protocol::SCHEMA_V2 {
            protocol::validate_response(method, &value)?;
        }
        Ok(value)
    }

    fn call_auto(&self, method: Method, req: Value, timeout: Duration, policy: NetworkPolicy) -> Result<Value> {
        if self.definition.schema == 1 {
            self.call_with_policy(method.as_str(), req, timeout, policy)
        } else {
            self.call_protocol(method.as_str(), req)
        }
    }

    pub fn probe_libraries(&self) -> Result<()> {
        self.libraries().map(|_| ())
    }

    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        if self.definition.schema == protocol::SCHEMA_V2 && !self.definition.has_libraries {
            return self.v2_libraries();
        }
        let value = self.call_auto(Method::Libraries, json!({}), NORMAL_TIMEOUT, self.policy())?;
        let list = value.as_array().cloned().unwrap_or_default();
        if list.len() > MAX_LIBRARIES {
            return Err(invalid_response("媒体库数量过多"));
        }
        let mut out = Vec::new();
        for item in list {
            let Some(obj) = item.as_object() else { continue };
            let Some(raw_id) = obj.get("id").and_then(codec::scalar_to_string) else { continue };
            let title = obj.get("title").and_then(codec::scalar_to_string).unwrap_or_else(|| raw_id.clone());
            let id = codec::encode("l", &[raw_id]);
            let category = obj
                .get("category")
                .and_then(Value::as_str)
                .map(str::to_string)
                .or_else(|| {
                    obj.get("home")
                        .and_then(Value::as_bool)
                        .map(|home| if home { "dvplayer" } else { "hidden" }.to_string())
                })
                .unwrap_or_else(|| "dvplayer".to_string());
            let poster = obj.get("posterPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
            out.push(MediaLibrary {
                id,
                title: title.chars().take(240).collect(),
                source_id: self.source_id.clone(),
                poster_path: poster,
                category,
            });
        }
        Ok(out)
    }

    /// v2 不强制 libraries：有首页时把栏目当作目录，只有 list 时给出一个源级默认目录。
    /// 源的 list 若要求真实的分类 ID，应显式实现 libraries 或保证栏目 ID 可用于 list。
    fn v2_libraries(&self) -> Result<Vec<MediaLibrary>> {
        if self.definition.has_home {
            return Ok(self
                .home()?
                .sections
                .into_iter()
                .map(|section| MediaLibrary {
                    id: section.id,
                    title: section.title,
                    source_id: self.source_id.clone(),
                    poster_path: None,
                    category: "dvplayer".into(),
                })
                .collect());
        }
        if self.definition.has_list {
            return Ok(vec![MediaLibrary {
                id: codec::encode("l", &[]),
                title: self.definition.name.chars().take(240).collect(),
                source_id: self.source_id.clone(),
                poster_path: None,
                category: "dvplayer".into(),
            }]);
        }
        Err(unsupported_protocol("libraries"))
    }

    /// v2 首页：栏目 ID 编码成媒体库 ID；moreId 按引用类型编码成库或条目 ID。
    pub fn home(&self) -> Result<HomeFeed> {
        if !self.definition.has_home {
            return Err(unsupported_protocol("home"));
        }
        let value = self.call_auto(Method::Home, json!({}), NORMAL_TIMEOUT, self.policy())?;
        let sections: &[Value] = match &value {
            Value::Array(sections) => sections,
            Value::Object(obj) => obj
                .get("sections")
                .and_then(Value::as_array)
                .map(Vec::as_slice)
                .unwrap_or(&[]),
            _ => return Err(invalid_response("首页响应必须是对象或数组")),
        };
        if sections.len() > protocol::MAX_SECTIONS {
            return Err(invalid_response("首页栏目过多"));
        }
        let mut out = Vec::new();
        for section in sections {
            let Some(obj) = section.as_object() else { continue };
            let Some(raw_id) = obj.get("id").and_then(codec::scalar_to_string) else { continue };
            let title = obj
                .get("title")
                .and_then(codec::scalar_to_string)
                .unwrap_or_else(|| raw_id.clone());
            let empty = Vec::new();
            let items = obj
                .get("items")
                .and_then(Value::as_array)
                .unwrap_or(&empty);
            let mut mapped = Vec::new();
            for item in items {
                if let Some(item) = self.map_item(item, None) {
                    mapped.push(item);
                }
            }
            out.push(HomeSection {
                id: codec::encode("l", &[raw_id]),
                title: title.chars().take(240).collect(),
                kind: obj
                    .get("kind")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .chars()
                    .take(32)
                    .collect(),
                more_id: obj.get("moreId").and_then(|value| {
                    let raw = codec::ref_to_string(value)?;
                    match codec::ref_kind(value).as_deref() {
                        Some("list" | "library" | "section") => Some(codec::encode("l", &[raw])),
                        _ => encode_ref_id(value, self.definition.schema),
                    }
                }),
                more_target: obj.get("moreId").and_then(|value| {
                    let kind = codec::ref_kind(value)?;
                    Some(match kind.as_str() {
                        "list" | "library" | "section" => "list",
                        _ => "item",
                    }.to_string())
                }),
                items: mapped,
            });
        }
        Ok(HomeFeed { sections: out })
    }

    /// 只有 home 没有 list 的源：栏目内容就是首页返回的条目，不存在第二页。
    fn home_section_items(&self, parts: &[String], page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        let Some(raw_id) = parts.first() else {
            return Err(not_found("媒体库标识无效"));
        };
        let library_id = codec::encode("l", &[raw_id.clone()]);
        let feed = self.home()?;
        let Some(section) = feed.sections.into_iter().find(|section| section.id == library_id) else {
            return Err(not_found("栏目不存在"));
        };
        let total = section.items.len();
        let start = (page as usize - 1)
            .checked_mul(page_size as usize)
            .unwrap_or(usize::MAX);
        let items: Vec<_> = section
            .items
            .into_iter()
            .skip(start)
            .take(page_size as usize)
            .collect();
        let has_more = start.saturating_add(items.len()) < total;
        Ok(Paged {
            items,
            total: total as i64,
            page,
            page_size,
            has_more: Some(has_more),
            next_cursor: None,
        })
    }

    /// v2 动态筛选定义；key/id、label/title、value/id 两种写法都接受。
    pub fn filters(&self) -> Result<Vec<FilterDefinition>> {
        self.filters_scoped(None, &ListQuery::default())
    }

    /// 按浏览范围及已选条件取筛选定义；v1 保持原来的空请求，避免存量源行为变化。
    pub fn filters_scoped(
        &self,
        scope_id: Option<&str>,
        query: &ListQuery,
    ) -> Result<Vec<FilterDefinition>> {
        if !self.definition.has_filters {
            return Err(unsupported_protocol("filters"));
        }
        let mut req = Map::new();
        if self.definition.schema == protocol::SCHEMA_V2 {
            if let Some(scope) = scope_id.filter(|scope| !scope.is_empty()) {
                let (tag, parts) = codec::decode(scope)?;
                let valid = match tag.as_str() {
                    "l" => parts.len() <= 1,
                    "i" => !parts.is_empty() && parts.len() <= 2,
                    _ => false,
                };
                if !valid {
                    return Err(not_found("筛选范围标识无效"));
                }
                if let Some(raw) = parts.first() {
                    req.insert("scope".into(), json!(raw));
                    if tag == "l" {
                        // 列表范围同时保留 list 已有的 libraryId 写法，方便作者复用。
                        req.insert("libraryId".into(), json!(raw));
                    }
                }
            }
            let filters = self.query_filters(query);
            if !filters.is_empty() {
                req.insert("filters".into(), Value::Object(filters));
            }
        }
        let value = self.call_auto(Method::Filters, Value::Object(req), NORMAL_TIMEOUT, self.policy())?;
        let list: &[Value] = match &value {
            Value::Array(list) => list,
            Value::Object(obj) => obj
                .get("filters")
                .or_else(|| obj.get("items"))
                .and_then(Value::as_array)
                .map(Vec::as_slice)
                .unwrap_or(&[]),
            _ => return Err(invalid_response("筛选响应必须是对象或数组")),
        };
        if list.len() > protocol::MAX_FILTERS {
            return Err(invalid_response("筛选定义过多"));
        }
        let mut out = Vec::new();
        for filter in list {
            let Some(obj) = filter.as_object() else { continue };
            let Some(key) = obj
                .get("key")
                .or_else(|| obj.get("id"))
                .and_then(codec::scalar_to_string)
            else {
                continue;
            };
            let empty = Vec::new();
            let options = obj
                .get("options")
                .and_then(Value::as_array)
                .unwrap_or(&empty);
            if options.len() > protocol::MAX_FILTER_OPTIONS {
                return Err(invalid_response("筛选选项过多"));
            }
            out.push(FilterDefinition {
                key,
                label: obj
                    .get("label")
                    .or_else(|| obj.get("title"))
                    .and_then(codec::scalar_to_string)
                    .unwrap_or_default()
                    .chars()
                    .take(240)
                    .collect(),
                kind: obj
                    .get("type")
                    .and_then(Value::as_str)
                    .unwrap_or("select")
                    .chars()
                    .take(32)
                    .collect(),
                options: options
                    .iter()
                    .filter_map(|option| {
                        let obj = option.as_object()?;
                        Some(FilterOption {
                            value: obj
                                .get("value")
                                .or_else(|| obj.get("id"))
                                .and_then(codec::scalar_to_string)?,
                            label: obj
                                .get("label")
                                .and_then(codec::scalar_to_string)
                                .unwrap_or_default()
                                .chars()
                                .take(240)
                                .collect(),
                        })
                    })
                    .collect(),
                depends_on: obj
                    .get("dependsOn")
                    .and_then(Value::as_object)
                    .and_then(|depends| depends.get("key"))
                    .and_then(codec::scalar_to_string),
            });
        }
        let mut keys = HashSet::with_capacity(out.len());
        for filter in &out {
            if !keys.insert(filter.key.as_str()) {
                return Err(invalid_response("筛选条件 key 重复"));
            }
            let mut path = HashSet::new();
            let mut current = Some(filter.key.as_str());
            while let Some(key) = current {
                if !path.insert(key) {
                    return Err(invalid_response("筛选依赖存在循环"));
                }
                current = out
                    .iter()
                    .find(|candidate| candidate.key.as_str() == key)
                    .and_then(|candidate| candidate.depends_on.as_deref());
            }
        }
        Ok(out)
    }

    /// 通用查询参数翻译成协议 filters；v1 只传 genre，保持存量源行为不变。
    fn query_filters(&self, query: &ListQuery) -> Map<String, Value> {
        let mut filters = Map::new();
        if self.definition.schema == protocol::SCHEMA_V2 {
            for (key, value) in &query.filters {
                filters.insert(key.clone(), value.clone());
            }
        }
        if let Some(genre) = query.genre.as_deref().filter(|genre| !genre.is_empty()) {
            filters.insert("genre".into(), json!(genre));
        }
        filters
    }

    pub fn items(&self, library_id: &str, page: i32, page_size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        let (tag, parts) = codec::decode(library_id)?;
        if tag != "l" || parts.len() > 1 {
            return Err(not_found("媒体库标识无效"));
        }
        let page = page.max(1);
        let page_size = page_size.clamp(1, MAX_ITEMS_PER_PAGE as i32);
        if !self.definition.has_list {
            if self.definition.schema == protocol::SCHEMA_V2 && query.cursor.is_some() {
                return Err(pagination::expired());
            }
            return self.home_section_items(&parts, page, page_size);
        }
        let mut req = Map::new();
        if let Some(raw_id) = parts.first() {
            req.insert("libraryId".into(), json!(raw_id));
        }
        self.fetch_page(Method::List, req, page, page_size, query, None)
    }

    pub fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        if !self.definition.has_search {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持搜索".into(),
                retryable: false,
            });
        }
        let query = query.trim();
        if query.is_empty() {
            return Ok(Vec::new());
        }
        let req = json!({ "query": query, "page": 1, "pageSize": 60 });
        let value = self.call_auto(Method::Search, req, NORMAL_TIMEOUT, self.policy())?;
        let (items, _, _, _) = self.parse_paged_parts(&value, 1, 60, None, None)?;
        Ok(items)
    }

    pub fn search_library(
        &self,
        library_id: &str,
        query: &str,
        page: i32,
        page_size: i32,
        options: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        if !self.definition.has_search {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持搜索".into(),
                retryable: false,
            });
        }
        let (tag, parts) = codec::decode(library_id)?;
        if tag != "l" || parts.len() > 1 {
            return Err(not_found("媒体库标识无效"));
        }
        let page = page.max(1);
        let page_size = page_size.clamp(1, MAX_ITEMS_PER_PAGE as i32);
        let query = query.trim();
        if query.is_empty() {
            return Ok(Paged::empty(page, page_size));
        }
        let mut req = Map::new();
        if let Some(raw_id) = parts.first() {
            req.insert("libraryId".into(), json!(raw_id));
        }
        req.insert("query".into(), json!(query));
        req.insert("page".into(), json!(page));
        req.insert("pageSize".into(), json!(page_size));
        let filters = self.query_filters(options);
        if !filters.is_empty() {
            req.insert("filters".into(), Value::Object(filters));
        }
        if let Some(cursor) = options.cursor.as_deref().filter(|cursor| !cursor.is_empty()) {
            req.insert("cursor".into(), json!(cursor));
        }
        if self.definition.schema == protocol::SCHEMA_V2 {
            if let Some(sort) = options.sort.as_deref().filter(|sort| !sort.is_empty()) {
                req.insert("sort".into(), json!(sort));
            }
            req.insert("descending".into(), json!(options.descending));
        }
        let value = self.call_auto(Method::Search, Value::Object(req), NORMAL_TIMEOUT, self.policy())?;
        self.parse_paged(
            &value,
            page,
            page_size,
            None,
            options.cursor.as_deref().filter(|cursor| !cursor.is_empty()),
        )
    }

    fn parse_paged(
        &self,
        value: &Value,
        page: i32,
        page_size: i32,
        parent_encoded: Option<String>,
        request_cursor: Option<&str>,
    ) -> Result<Paged<MediaItem>> {
        let (items, has_more, total, next_cursor) =
            self.parse_paged_parts(value, page, page_size, parent_encoded, request_cursor)?;
        let total = total.unwrap_or_else(|| {
            if self.definition.schema == protocol::SCHEMA_V2 || has_more {
                -1
            } else {
                (page as i64 - 1) * page_size as i64 + items.len() as i64
            }
        });
        Ok(Paged {
            items,
            total,
            page,
            page_size,
            has_more: Some(has_more),
            next_cursor,
        })
    }

    fn parse_paged_parts(
        &self,
        value: &Value,
        page: i32,
        page_size: i32,
        parent_encoded: Option<String>,
        request_cursor: Option<&str>,
    ) -> Result<(Vec<MediaItem>, bool, Option<i64>, Option<String>)> {
        let obj = value.as_object().ok_or_else(|| invalid_response("分页响应不是对象"))?;
        let list = obj.get("items").and_then(Value::as_array).cloned().unwrap_or_default();
        if list.len() > MAX_ITEMS_PER_PAGE {
            return Err(invalid_response("分页条目过多"));
        }
        let mut items = Vec::new();
        if self.definition.schema == protocol::SCHEMA_V2 {
            let mut seen = HashSet::with_capacity(list.len());
            for item in &list {
                let mapped = self
                    .map_item(item, parent_encoded.as_deref())
                    .ok_or_else(|| invalid_response("分页条目无效"))?;
                if !seen.insert(mapped.id.clone()) {
                    return Err(invalid_response("分页包含重复条目 ID"));
                }
                items.push(mapped);
            }
        } else {
            for item in &list {
                if let Some(mapped) = self.map_item(item, parent_encoded.as_deref()) {
                    items.push(mapped);
                }
            }
        }
        let has_more_explicit = obj.get("hasMore").and_then(Value::as_bool);
        let next_cursor = obj
            .get("nextCursor")
            .and_then(Value::as_str)
            .filter(|cursor| !cursor.is_empty() && cursor.len() <= protocol::MAX_CURSOR_BYTES)
            .map(str::to_string);
        let has_next_cursor = next_cursor.is_some();
        let total_raw = obj.get("total").and_then(Value::as_i64).filter(|n| *n >= 0);
        let has_more = match has_more_explicit {
            Some(flag) => flag || has_next_cursor,
            None if has_next_cursor => true,
            None => match total_raw {
                Some(total) => (page as i64) * (page_size as i64) < total,
                None => false,
            },
        };
        if self.definition.schema == protocol::SCHEMA_V2 {
            if has_more_explicit == Some(false) && has_next_cursor {
                return Err(invalid_response("分页结束标记与 nextCursor 矛盾"));
            }
            if request_cursor.is_some() && next_cursor.as_deref() == request_cursor {
                return Err(invalid_response("分页游标没有进展"));
            }
            if items.is_empty() && has_more {
                return Err(invalid_response("分页空页没有进展"));
            }
            if request_cursor.is_some() && has_more && !has_next_cursor {
                return Err(invalid_response("分页游标没有进展"));
            }
        }
        let total = if self.definition.schema == protocol::SCHEMA_V2 {
            // 游标页可能很短，不能用 page × pageSize 伪造总数；未知就保持未知。
            total_raw
        } else {
            total_raw.or_else(|| {
                if has_more {
                    None
                } else {
                    Some((page as i64 - 1) * page_size as i64 + items.len() as i64)
                }
            })
        };
        Ok((items, has_more, total, next_cursor))
    }

    fn map_item(&self, value: &Value, parent_encoded: Option<&str>) -> Option<MediaItem> {
        let obj = value.as_object()?;
        let raw_id = obj
            .get("id")
            .and_then(codec::ref_to_string)
            .or_else(|| obj.get("ref").and_then(codec::ref_to_string))?;
        if raw_id.len() > 1024 {
            return None;
        }
        let title = obj
            .get("title")
            .and_then(codec::scalar_to_string)
            .filter(|s| !s.is_empty())?;
        let kind = obj
            .get("kind")
            .and_then(Value::as_str)
            .map(|raw| kind_from_str(raw, self.definition.schema))
            .or_else(|| obj.get("id").and_then(codec::ref_kind).map(|raw| kind_from_str(&raw, self.definition.schema)))
            .or_else(|| obj.get("ref").and_then(codec::ref_kind).map(|raw| kind_from_str(&raw, self.definition.schema)))
            .unwrap_or(MediaKind::Unknown);
        let id = encode_item_id(&raw_id, kind, self.definition.schema);
        let poster = obj
            .get("posterPath")
            .and_then(Value::as_str)
            .and_then(|raw| self.clean_url(raw));
        let backdrop = obj
            .get("backdropPath")
            .and_then(Value::as_str)
            .and_then(|raw| self.clean_url(raw));
        let parent_id = parent_encoded
            .map(|s| s.to_string())
            .or_else(|| obj.get("parentId").and_then(|value| encode_ref_id(value, self.definition.schema)));
        let episode_count = obj.get("episodeCount").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let local_episode_count = obj.get("localEpisodeCount").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let episode_number = obj.get("episodeNumber").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let season_number = obj.get("seasonNumber").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let overview = obj.get("overview").and_then(Value::as_str).map(|s| s.chars().take(65536).collect::<String>());
        let resolution = obj.get("resolution").and_then(Value::as_str).map(|s| s.chars().take(64).collect::<String>());
        let rating = obj.get("rating").and_then(Value::as_f64).filter(|n| *n >= 0.0 && *n <= 10.0);
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let parent_meta = parent_id.as_ref().and_then(|pid| state.meta.get(pid)).cloned();
        let parent_title = obj
            .get("parentTitle")
            .and_then(codec::scalar_to_string)
            .or_else(|| parent_meta.as_ref().map(|m| m.title.clone()));
        let series_title = obj
            .get("seriesTitle")
            .and_then(codec::scalar_to_string)
            .or_else(|| parent_meta.as_ref().and_then(|m| m.series_title.clone().or(Some(m.title.clone()))));
        let series_id = obj
            .get("seriesId")
            .and_then(|value| encode_ref_id(value, self.definition.schema))
            .or_else(|| parent_meta.as_ref().and_then(|m| m.series_id.clone()))
            .or_else(|| match kind {
                MediaKind::Season | MediaKind::Episode => parent_id.clone(),
                _ => None,
            });
        let progress = state
            .progress
            .get(&id)
            .map(|entry| {
                if entry.duration_seconds > 0 {
                    (entry.position_seconds as f64 / entry.duration_seconds as f64).clamp(0.0, 1.0)
                } else {
                    0.0
                }
            })
            .unwrap_or(0.0);
        let last_played = state.progress.get(&id).map(|e| (e.updated_at_ms / 1000) as i64);
        let is_favorite = state.favorites.iter().any(|fav| fav == &id);
        let is_watched = state.watched.get(&id).copied();
        let item = MediaItem {
            id: id.clone(),
            title: title.chars().take(240).collect(),
            kind,
            source_id: self.source_id.clone(),
            poster_path: poster.clone(),
            backdrop_path: backdrop.clone(),
            parent_id: parent_id.clone(),
            parent_title: parent_title.clone(),
            episode_count,
            local_episode_count,
            episode_number,
            season_number,
            overview: overview.clone(),
            resolution,
            rating,
            progress,
            last_played,
            is_favorite,
            is_watched,
            ..MediaItem::default()
        };
        state.meta.insert(
            id.clone(),
            ItemMeta {
                item_id: id.clone(),
                title: item.title.clone(),
                kind,
                poster_path: poster,
                backdrop_path: backdrop,
                parent_id: parent_id.clone(),
                parent_title: parent_title.clone(),
                series_id,
                series_title,
                season_number,
                episode_number,
                overview,
                ..ItemMeta::default()
            },
        );
        state.dirty = true;
        drop(state);
        Some(item)
    }

    fn clean_url(&self, raw: &str) -> Option<String> {
        let url = net::clean_web_url(raw.trim(), None)?;
        let policy = self.image_policy();
        net::authorize_url(&policy, &url).ok()?;
        Some(url)
    }

    fn remember_lines(&self, item_id: &str, lines: &[Value]) {
        if self.definition.schema != protocol::SCHEMA_V2 {
            return;
        }
        let mut cache = self.lines.lock().unwrap_or_else(|p| p.into_inner());
        if lines.len() < 2 {
            cache.remove(item_id);
            return;
        }
        if cache.len() >= 64 && !cache.contains_key(item_id) {
            cache.pop_first();
        }
        let rows = lines.iter().enumerate().map(|(index, line)| {
            let id = line["id"].as_str().expect("validated line");
            crate::models::ItemSource {
                item_id: if index == 0 { item_id.to_owned() } else {
                    format!("{item_id}!{}", codec::encode("r", &[id.to_owned()]))
                },
                label: Some(line["name"].as_str().filter(|s| !s.is_empty()).unwrap_or(id).to_owned()),
                source_id: self.source_id.clone(),
                source_name: self.definition.name.clone(),
                resolution: None,
                progress: 0.0,
                available: true,
            }
        }).collect();
        cache.insert(item_id.to_owned(), rows);
    }

    pub(super) fn versions(&self, item_id: &str) -> Vec<crate::models::ItemSource> {
        self.lines.lock().unwrap_or_else(|p| p.into_inner())
            .get(play_unit(item_id)).cloned().unwrap_or_default()
    }

    pub fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        let item_id = play_unit(item_id);
        let (raw_id, kind) = decode_item_id(item_id, self.definition.schema, "条目标识无效，请重新打开")?;
        let raw_id = &raw_id;
        let reference = request_ref(raw_id, kind, self.definition.schema);
        let req = json!({ "id": reference.clone(), "itemId": reference, "refresh": false });
        let value = self.call_auto(Method::Detail, req, NORMAL_TIMEOUT, self.policy())?;
        let obj = value.as_object().ok_or_else(|| invalid_response("详情响应不是对象"))?;
        if let Some(lines) = obj.get("lines").and_then(Value::as_array) {
            self.remember_lines(item_id, lines);
        }
        let title = obj
            .get("title")
            .and_then(codec::scalar_to_string)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| invalid_response("详情缺少标题"))?;
        let kind = obj
            .get("kind")
            .and_then(Value::as_str)
            .map(|raw| kind_from_str(raw, self.definition.schema))
            .or_else(|| obj.get("ref").and_then(codec::ref_kind).map(|raw| kind_from_str(&raw, self.definition.schema)))
            .or_else(|| obj.get("id").and_then(codec::ref_kind).map(|raw| kind_from_str(&raw, self.definition.schema)))
            .unwrap_or(MediaKind::Unknown);
        let poster = obj.get("posterPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let backdrop = obj.get("backdropPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let overview = obj.get("overview").and_then(Value::as_str).map(|s| s.chars().take(65536).collect::<String>());
        let episode_count = obj.get("episodeCount").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let local_episode_count = obj.get("localEpisodeCount").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let play_item_id = obj
            .get("playItemId")
            .and_then(|value| encode_ref_id(value, self.definition.schema));
        let parent_id = obj
            .get("parentId")
            .and_then(|value| encode_ref_id(value, self.definition.schema));
        let parent_title = obj.get("parentTitle").and_then(codec::scalar_to_string);
        let series_title = obj.get("seriesTitle").and_then(codec::scalar_to_string);
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let is_favorite = Some(state.favorites.iter().any(|fav| fav == item_id));
        let is_watched = state.watched.get(item_id).copied();
        drop(state);
        let meta = ItemMeta {
            item_id: item_id.to_string(),
            title: title.clone(),
            kind,
            poster_path: poster.clone(),
            backdrop_path: backdrop.clone(),
            parent_id: parent_id.clone(),
            parent_title,
            series_title,
            overview: overview.clone(),
            ..ItemMeta::default()
        };
        self.store_meta(meta);
        Ok(MediaDetail {
            id: item_id.to_string(),
            title: title.chars().take(240).collect(),
            kind,
            overview,
            poster_path: poster.clone(),
            backdrop_path: backdrop,
            episode_count,
            local_episode_count,
            play_item_id,
            parent_id,
            is_favorite,
            is_watched,
            ..MediaDetail::default()
        })
    }

    pub fn children(&self, parent_id: &str, page: i32, page_size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        if !self.definition.has_children {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持分集".into(),
                retryable: false,
            });
        }
        let (raw_parent, decoded_kind) = decode_item_id(parent_id, self.definition.schema, "父级条目标识无效")?;
        let page = page.max(1);
        let page_size = page_size.clamp(1, MAX_ITEMS_PER_PAGE as i32);
        let parent_reference = request_ref(&raw_parent, decoded_kind, self.definition.schema);
        let mut req = Map::new();
        req.insert("parentId".into(), parent_reference.clone());
        if self.definition.schema == protocol::SCHEMA_V2 {
            // v2 作者侧统一使用 id／引用；保留 parentId 供既有源平滑过渡。
            req.insert("id".into(), parent_reference);
        }
        {
            let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
            if !state.meta.contains_key(parent_id) {
                drop(state);
                let _ = self.detail(parent_id);
            }
        }
        if self.definition.schema == protocol::SCHEMA_V2 {
            let parent_kind = if decoded_kind != MediaKind::Unknown {
                Some(decoded_kind)
            } else {
                self.state
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .meta
                    .get(parent_id)
                    .map(|meta| meta.kind)
            };
            let relation = match parent_kind {
                Some(MediaKind::Season) => Some("episodes"),
                Some(MediaKind::Collection) => Some("members"),
                Some(MediaKind::Series) | Some(MediaKind::Folder)
                    if query.recursive || query.kinds.iter().any(|kind| kind == "episode") =>
                {
                    Some("episodes")
                }
                Some(MediaKind::Series) => Some("seasons"),
                Some(MediaKind::Folder) => Some("members"),
                _ => None,
            };
            if let Some(relation) = relation {
                req.insert("relation".into(), json!(relation));
            }
        }
        self.fetch_page(Method::Children, req, page, page_size, query, Some(parent_id))
    }

    /// 直播节目单：脚本 `programmes(env, req)` 返回的秒/毫秒时间统一成毫秒，
    /// 可播放条目 ID 保持不透明，不在客户端拼装。
    pub fn live_programmes(&self, channel_id: &str, refresh: bool) -> Result<Vec<LiveProgramme>> {
        if !self.definition.has_programmes {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持直播节目单".into(),
                retryable: false,
            });
        }
        let (raw_channel, channel_kind) = decode_item_id(channel_id, self.definition.schema, "频道标识无效，请重新打开")?;
        let raw_channel = &raw_channel;
        let channel_ref = request_ref(raw_channel, channel_kind, self.definition.schema);
        let value = self.call_auto(
            Method::Programmes,
            json!({ "channelId": channel_ref.clone(), "id": channel_ref, "refresh": refresh }),
            NORMAL_TIMEOUT,
            self.media_policy(),
        )?;
        let list = if let Some(array) = value.as_array() {
            array.clone()
        } else {
            value
                .get("items")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default()
        };
        if list.len() > MAX_PROGRAMMES {
            return Err(invalid_response("节目单条目过多"));
        }
        let now = crate::custom::store::now_ms() as i64;
        let mut out = Vec::with_capacity(list.len());
        for (index, item) in list.iter().enumerate() {
            let Some(obj) = item.as_object() else { continue };
            let Some(title) = obj.get("title").and_then(codec::scalar_to_string).filter(|s| !s.is_empty()) else {
                continue;
            };
            let Some(start_ms) = programme_time(obj, "startMs", "startTime") else {
                continue;
            };
            let end_ms = programme_time(obj, "endMs", "endTime").or_else(|| {
                obj.get("duration").and_then(Value::as_i64).and_then(|seconds| {
                    if seconds > 0 {
                        Some(start_ms.saturating_add(seconds.saturating_mul(1000)))
                    } else {
                        None
                    }
                })
            });
            let calculated_live = end_ms
                .map(|end| start_ms < end && start_ms <= now && now < end)
                .unwrap_or(false);
            let is_live = if self.definition.schema == protocol::SCHEMA_V2 {
                calculated_live
            } else {
                obj
                    .get("current")
                    .or_else(|| obj.get("live"))
                    .and_then(Value::as_bool)
                    .unwrap_or(calculated_live)
            };
            let interval_valid = end_ms.map(|end| end > start_ms).unwrap_or(true);
            let ended = end_ms
                .map(|end| end <= now && (self.definition.schema != protocol::SCHEMA_V2 || interval_valid))
                .unwrap_or(false);
            let can_catchup = obj
                .get("canCatchup")
                .or_else(|| obj.get("catchup"))
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let raw_play = obj
                .get("playItemId")
                .or_else(|| obj.get("playId"));
            let play_item_id = if ended && can_catchup {
                raw_play.and_then(|value| encode_ref_id(value, self.definition.schema))
            } else {
                None
            };
            let raw_id = obj
                .get("id")
                .and_then(codec::scalar_to_string)
                .unwrap_or_else(|| format!("{raw_channel}:{start_ms}:{index}"));
            let id = codec::encode("p", &[raw_channel.to_string(), raw_id, start_ms.to_string(), end_ms.unwrap_or(0).to_string()]);
            let poster_path = obj.get("posterPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
            let description = obj.get("description").and_then(Value::as_str).or_else(|| obj.get("overview").and_then(Value::as_str));
            out.push(LiveProgramme {
                id,
                title: title.chars().take(240).collect(),
                description: description.map(|s| s.chars().take(4096).collect()),
                poster_path,
                start_ms,
                end_ms,
                can_catchup: can_catchup && ended && play_item_id.is_some(),
                is_live,
                play_item_id,
            });
        }
        out.sort_by_key(|p| p.start_ms);
        Ok(out)
    }

    pub fn resolve_meta(&self, item_id: &str) -> Result<Option<ItemMeta>> {
        if !self.definition.has_resolve_meta {
            return Ok(None);
        }
        let Ok((raw_id, kind)) = decode_item_id(item_id, self.definition.schema, "条目标识无效") else {
            return Ok(None);
        };
        let raw_id = &raw_id;
        let reference = request_ref(raw_id, kind, self.definition.schema);
        let value = self.call_auto(
            Method::ResolveMeta,
            json!({ "itemId": reference.clone(), "id": reference }),
            NORMAL_TIMEOUT,
            self.media_policy(),
        )?;
        let Some(obj) = value.as_object() else { return Ok(None) };
        let Some(title) = obj.get("title").and_then(codec::scalar_to_string).filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        let poster_path = obj.get("posterPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let backdrop_path = obj.get("backdropPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let series_id = obj.get("seriesId").and_then(|value| encode_ref_id(value, self.definition.schema));
        let parent_id = obj.get("parentId").and_then(|value| encode_ref_id(value, self.definition.schema));
        let meta = ItemMeta {
            item_id: item_id.to_string(),
            title,
            kind: obj
                .get("kind")
                .and_then(Value::as_str)
                .map(|raw| kind_from_str(raw, self.definition.schema))
                .or_else(|| obj.get("ref").and_then(codec::ref_kind).map(|raw| kind_from_str(&raw, self.definition.schema)))
                .or_else(|| obj.get("id").and_then(codec::ref_kind).map(|raw| kind_from_str(&raw, self.definition.schema)))
                .unwrap_or(MediaKind::Unknown),
            poster_path,
            backdrop_path,
            parent_id: parent_id.or_else(|| series_id.clone()),
            parent_title: obj.get("parentTitle").and_then(codec::scalar_to_string),
            series_id,
            series_title: obj.get("seriesTitle").and_then(codec::scalar_to_string),
            season_number: obj.get("seasonNumber").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()),
            episode_number: obj.get("episodeNumber").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()),
            overview: obj.get("overview").and_then(Value::as_str).map(|s| s.chars().take(65536).collect()),
            ..ItemMeta::default()
        };
        self.store_meta(meta.clone());
        Ok(Some(meta))
    }

    pub fn play_plan(&self, item_id: &str) -> Result<PlayPlan> {
        let line = if let Some((_, suffix)) = item_id.split_once('!') {
            let (tag, mut parts) = codec::decode(suffix)?;
            if self.definition.schema != protocol::SCHEMA_V2 || tag != "r" || parts.len() != 1 || parts[0].is_empty() {
                return Err(not_found("播放线路无效，请重新选择"));
            }
            parts.pop()
        } else {
            None
        };
        let item_id = play_unit(item_id);
        let (raw_id, kind) = decode_item_id(item_id, self.definition.schema, "条目标识无效，请重新打开")?;
        let raw_id = &raw_id;
        let reference = request_ref(raw_id, kind, self.definition.schema);
        let mut req = json!({ "itemId": reference.clone(), "id": reference, "purpose": "play" });
        if let Some(id) = &line {
            req["lineId"] = json!(id);
        }
        // 播放解析阶段可能预读媒体初始化数据；与 protocol_policy(Method::Play) 保持一致。
        let value = self.call_auto(Method::Play, req, PLAY_TIMEOUT, self.protocol_policy(Method::Play))?;
        let sources = value
            .get("sources")
            .and_then(Value::as_array)
            .ok_or_else(|| invalid_response("播放响应缺少 sources"))?;
        if sources.is_empty() || sources.len() > MAX_STREAMS {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "没有可播放的媒体线路".into(),
                retryable: false,
            });
        }
        let policy = self.media_policy();
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let progress = state.progress.get(item_id).cloned();
        let meta = state.meta.get(item_id).cloned();
        drop(state);
        if line.is_none() && sources.len() > 1 {
            self.remember_lines(item_id, sources);
        }
        let mut last_error: Option<MediaError> = None;
        for source in sources {
            if let Some(id) = &line {
                if source.get("id").and_then(Value::as_str) != Some(id.as_str()) {
                    continue;
                }
            } else if self.definition.schema == protocol::SCHEMA_V2 && last_error.is_some() {
                break;
            }
            let Some(obj) = source.as_object() else { continue };
            let raw_url = obj.get("url").and_then(Value::as_str).unwrap_or("").trim();
            if raw_url.is_empty() {
                continue;
            }
            let url = match net::authorize_url(&policy, raw_url) {
                Ok(url) => url,
                Err(err) => {
                    last_error = Some(err);
                    continue;
                }
            };
            let (audio_url, decryption_key) = match cenc_playback(obj, &policy) {
                Ok(value) => value,
                Err(err) => {
                    last_error = Some(err);
                    continue;
                }
            };
            let headers = parse_headers(obj.get("headers"))?;
            let name = obj.get("name").and_then(Value::as_str).map(|s| s.chars().take(160).collect::<String>());
            let mime = obj.get("mime").and_then(Value::as_str).unwrap_or("").to_string();
            let stream_id = obj.get("id").and_then(codec::scalar_to_string).unwrap_or_else(|| "main".into());
            let manifest = obj.get("manifest").and_then(Value::as_str).map(|s| s.to_string());
            let processor = obj.get("processor").and_then(Value::as_object).map(|proc| MediaProcessor {
                playlist: proc.get("playlist").and_then(Value::as_bool).unwrap_or(false),
                request: proc.get("request").and_then(Value::as_bool).unwrap_or(false),
                context: proc.get("context").cloned().unwrap_or(Value::Null),
            });
            let source = PlaySource {
                item_id: item_id.to_string(),
                title: name.clone().unwrap_or_else(|| meta.as_ref().map(|m| m.title.clone()).unwrap_or_default()),
                url,
                headers: headers.clone(),
                is_direct: true,
                disc: false,
                media_guid: codec::encode("m", &[self.source_id.clone(), raw_id.to_string(), stream_id]),
                video_guid: None,
                audio_guid: None,
                subtitle_guid: None,
                position_seconds: progress.as_ref().map(|p| p.position_seconds).unwrap_or(0),
                duration_seconds: progress.as_ref().map(|p| p.duration_seconds).unwrap_or(0),
                overview: meta.as_ref().and_then(|m| m.overview.clone()),
                poster_path: meta.as_ref().and_then(|m| m.poster_path.clone()),
                resolution: name.as_deref().and_then(parse_resolution),
                color_range: None,
                dolby_vision: false,
                dv_profile: None,
                video_codec: None,
                audio_codec: None,
                audio_streams: Vec::new(),
                subtitle_streams: Vec::new(),
                proxy: self.proxy.clone(),
                audio_url,
                decryption_key,
            };
            return Ok(PlayPlan {
                source,
                processor,
                manifest,
                mime,
                stream_headers: headers,
            });
        }
        Err(last_error.unwrap_or_else(|| MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "没有可播放的媒体线路".into(),
            retryable: false,
        }))
    }

    pub fn media_playlist(&self, context: &Value) -> Result<Value> {
        if !self.definition.has_media_playlist {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个源没有动态媒体清单".into(),
                retryable: false,
            });
        }
        let req = json!({ "context": context });
        self.call_auto(Method::MediaPlaylist, req, PROBE_TIMEOUT, self.media_policy())
    }

    pub fn media_request(&self, context: &Value, url: &str, headers: &BTreeMap<String, String>) -> Result<(String, BTreeMap<String, String>)> {
        if !self.definition.has_media_request {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个源没有逐请求媒体回调".into(),
                retryable: false,
            });
        }
        let req = json!({ "context": context, "url": url, "headers": headers });
        let value = self.call_auto(Method::MediaRequest, req, NORMAL_TIMEOUT, self.media_policy())?;
        let obj = value.as_object().ok_or_else(|| invalid_response("媒体回调响应不是对象"))?;
        let out_url = obj.get("url").and_then(Value::as_str).unwrap_or(url);
        let out_url = net::authorize_url(&self.media_policy(), out_url.trim())?;
        let mut out_headers = BTreeMap::new();
        if let Some(map) = obj.get("headers") {
            let parsed = parse_headers(Some(map))?;
            for header in parsed {
                out_headers.insert(header.name, header.value);
            }
        }
        Ok((out_url, out_headers))
    }

    fn store_meta(&self, meta: ItemMeta) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let existing = state.meta.get(&meta.item_id).cloned().unwrap_or_default();
        let merged = ItemMeta {
            item_id: meta.item_id.clone(),
            title: if meta.title.is_empty() { existing.title } else { meta.title },
            kind: if meta.kind == MediaKind::Unknown { existing.kind } else { meta.kind },
            poster_path: meta.poster_path.or(existing.poster_path),
            backdrop_path: meta.backdrop_path.or(existing.backdrop_path),
            parent_id: meta.parent_id.or(existing.parent_id),
            parent_title: meta.parent_title.or(existing.parent_title),
            series_id: meta.series_id.or(existing.series_id),
            series_title: meta.series_title.or(existing.series_title),
            season_number: meta.season_number.or(existing.season_number),
            episode_number: meta.episode_number.or(existing.episode_number),
            overview: meta.overview.or(existing.overview),
        };
        state.meta.insert(merged.item_id.clone(), merged);
        state.dirty = true;
    }

    pub fn image_source(&self, path: &str) -> Result<ImageSource> {
        if self.definition.schema == protocol::SCHEMA_V2 && self.definition.has_image {
            let cache_key = path.trim();
            let path = net::authorize_url(&self.image_policy(), cache_key)?;
            let value = self.call_protocol("image", json!({ "url": path }))?;
            let obj = value.as_object().ok_or_else(|| invalid_response("图片响应不是对象"))?;
            let raw = obj
                .get("url")
                .and_then(Value::as_str)
                .ok_or_else(|| invalid_response("图片响应没有可授权的 url"))?;
            let url = net::authorize_url(&self.image_policy(), raw.trim())?;
            let mut headers = parse_headers(obj.get("headers"))?;
            if !headers.iter().any(|header| header.name.eq_ignore_ascii_case("user-agent")) {
                headers.extend(net::image_headers(&self.manifest.user_agent));
            }
            if let Some(decode) = obj.get("decode").filter(|v| !v.is_null()) {
                if !self.has_capability("crypto") || !self.has_capability("http") {
                    return Err(MediaError::Custom {
                        code: "NOT_ALLOWED".into(),
                        message: "图片处理需要 http 和 crypto 能力".into(),
                        retryable: false,
                    });
                }
                let scoped_key = format!("{}:{cache_key}", self.manifest.asset_id);
                // 命中磁盘缓存就跳过抓图和解密：首页第二遍打开不再逐张重打 CDN。
                if let Some(source) = inline_cached(&self.data_dir, &scoped_key) {
                    return Ok(source);
                }
                let timeout = Duration::from_secs(12);
                let policy = self.image_policy();
                let ctx = net::RequestContext {
                    policy: &policy,
                    cancel: &CancelToken::new(),
                    deadline: std::time::Instant::now() + timeout,
                };
                let spec = net::HttpRequestSpec {
                    url,
                    headers: headers.into_iter().map(|h| (h.name, h.value)).collect(),
                    timeout,
                    max_bytes: 2 * 1024 * 1024,
                    ..Default::default()
                };
                // 图片域对封面会偶发 403（签名 / 限流），同一张图立刻重试一次通常就过了。
                // 重试共用同一个 deadline，总耗时不会翻倍；只重试明确的瞬态状态。
                let mut attempt = 0;
                let response = loop {
                    let response = net::send(&ctx, &spec)?;
                    if response.status == 200 || attempt >= 1 || !retryable_image_status(response.status) {
                        break response;
                    }
                    attempt += 1;
                    std::thread::sleep(Duration::from_millis(250));
                };
                if response.status != 200 {
                    return Err(invalid_response(&format!("图片请求失败（HTTP {}）", response.status)));
                }
                return inline_image(&self.data_dir, &scoped_key, decode, &response.body);
            }
            return Ok(ImageSource {
                url,
                headers,
                proxy: self.proxy.clone(),
                object_id: None,
            });
        }
        let url = net::authorize_url(&self.image_policy(), path.trim())?;
        Ok(ImageSource {
            url,
            headers: net::image_headers(&self.manifest.user_agent),
            proxy: self.proxy.clone(),
            object_id: None,
        })
    }
}

// 偶发的拒绝 / 限流值得重试一次；4xx 的其它状态（过期 / 越权）重试也只是白打一次。
fn retryable_image_status(status: u16) -> bool {
    matches!(status, 403 | 408 | 425 | 429) || (500..600).contains(&status)
}

/// 解密后的封面先落到 `<dataDir>/custom-sources/inline-images/`，返回 `file://`。
/// 三端都读本地文件，省掉 base64 膨胀和三套 data URL 解码；命中缓存时完全跳过
/// 网络与解密；写盘失败仍回退 data URL，功能不丢。
fn inline_image(data_dir: &str, cache_key: &str, spec: &Value, body: &[u8]) -> Result<ImageSource> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    let cache_path = inline_cache_path(data_dir, cache_key);
    if let Some(source) = inline_cached(data_dir, cache_key) {
        return Ok(source);
    }
    fn block(value: &Value) -> Result<zeroize::Zeroizing<[u8; 16]>> {
        let mut out = zeroize::Zeroizing::new([0; 16]);
        let text = value.as_str().ok_or_else(|| invalid_response("缺少图片处理参数"))?;
        for (i, byte) in out.iter_mut().enumerate() {
            *byte = text.get(2 * i..2 * i + 2).and_then(|s| u8::from_str_radix(s, 16).ok())
                .ok_or_else(|| invalid_response("图片处理参数无效"))?;
        }
        Ok(out)
    }
    let bytes = crate::custom::crypto::aes(true, "cbc", &*block(&spec["key"])?, &*block(&spec["iv"])?,
        body, spec["padding"].as_str().unwrap_or_default())?;
    let mime = match bytes.as_slice() {
        [0xff, 0xd8, 0xff, ..] => "jpeg",
        [137, 80, 78, 71, 13, 10, 26, 10, ..] => "png",
        [b'R', b'I', b'F', b'F', _, _, _, _, b'W', b'E', b'B', b'P', ..] => "webp",
        _ => return Err(invalid_response("图片格式不受支持")),
    };
    if write_atomic(&cache_path, &bytes[..]).is_ok() {
        let count = INLINE_WRITES.fetch_add(1, Ordering::Relaxed) + 1;
        if count % 32 == 0 {
            clean_inline_cache(&inline_cache_dir(data_dir));
        }
        if let Some(source) = image_from_file(&cache_path) {
            return Ok(source);
        }
    }
    let mut url = format!("data:image/{mime};base64,");
    STANDARD.encode_string(bytes, &mut url);
    Ok(ImageSource { url, headers: Vec::new(), proxy: String::new(), object_id: None })
}

const INLINE_CACHE_SUBDIR: &str = "inline-images";
const INLINE_CACHE_BUDGET: u64 = 128 * 1024 * 1024;
const INLINE_CACHE_MAX_AGE: Duration = Duration::from_secs(30 * 24 * 60 * 60);
static INLINE_WRITES: AtomicUsize = AtomicUsize::new(0);

fn inline_cache_dir(data_dir: &str) -> PathBuf {
    crate::custom::store::root(data_dir).join(INLINE_CACHE_SUBDIR)
}

fn inline_cache_path(data_dir: &str, key: &str) -> PathBuf {
    use sha2::{Digest, Sha256};
    let mut hasher = Sha256::new();
    hasher.update(key.as_bytes());
    let digest = hasher.finalize();
    let mut name = String::with_capacity(32);
    for byte in digest.iter().take(16) {
        name.push_str(&format!("{byte:02x}"));
    }
    inline_cache_dir(data_dir).join(name + ".img")
}

fn inline_cached(data_dir: &str, cache_key: &str) -> Option<ImageSource> {
    let path = inline_cache_path(data_dir, cache_key);
    let meta = std::fs::metadata(&path).ok()?;
    if meta.len() == 0 {
        return None;
    }
    image_from_file(&path)
}

fn image_from_file(path: &Path) -> Option<ImageSource> {
    let url = url::Url::from_file_path(path).ok()?.to_string();
    Some(ImageSource { url, headers: Vec::new(), proxy: String::new(), object_id: None })
}

/// 先写同目录临时文件再改名：中途失败不会留下半张坏图。
fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let stamp = SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|value| value.as_nanos())
        .unwrap_or(0);
    let tmp = path.with_extension(format!("tmp-{}-{stamp}", std::process::id()));
    std::fs::write(&tmp, bytes)?;
    if let Err(err) = std::fs::rename(&tmp, path) {
        let _ = std::fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(())
}

/// 超龄或超出预算时按最后修改时间删最旧的；并发写只会互相跳过，不会删错目录。
fn clean_inline_cache(dir: &Path) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    let now = SystemTime::now();
    let mut files: Vec<(SystemTime, u64, PathBuf)> = Vec::new();
    let mut total = 0u64;
    for entry in entries.flatten() {
        let path = entry.path();
        // 只清理已落盘的 .img，跳过并发写入中的临时文件（.tmp-*）。
        if path.extension().and_then(|e| e.to_str()) != Some("img") {
            continue;
        }
        let Ok(meta) = entry.metadata() else { continue };
        if !meta.is_file() {
            continue;
        }
        let modified = meta.modified().unwrap_or(now);
        if now.duration_since(modified).unwrap_or_default() > INLINE_CACHE_MAX_AGE {
            let _ = std::fs::remove_file(&path);
            continue;
        }
        total = total.saturating_add(meta.len());
        files.push((modified, meta.len(), path));
    }
    if total <= INLINE_CACHE_BUDGET {
        return;
    }
    files.sort_by(|a, b| a.0.cmp(&b.0));
    for (_, len, path) in files {
        if total <= INLINE_CACHE_BUDGET {
            break;
        }
        if std::fs::remove_file(&path).is_ok() {
            total = total.saturating_sub(len);
        }
    }
}

/// 受保护媒体（ClearKey CENC）的播放参数：
/// - `cencDash`：音视频各一条自初始化 fMP4，播放端把音轨通过 mpv `--audio-file`
///   挂到视频轨上，并把 ClearKey 交给 lavf 的 mov 解封装解密；
/// - `cenc`：原生单个加密 MP4，直接原地址 + ClearKey 解密；
/// 解密只使用源脚本返回的短时密钥，不固化到配置或日志。
fn cenc_playback(obj: &Map<String, Value>, policy: &NetworkPolicy) -> Result<(String, String)> {
    if let Some(dash) = obj.get("cencDash").and_then(Value::as_object) {
        let audio_raw = dash
            .get("audio")
            .and_then(Value::as_object)
            .and_then(|audio| audio.get("url"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| !value.is_empty())
            .ok_or_else(|| invalid_response("加密 DASH 缺少音轨地址"))?;
        let audio_url = net::authorize_url(policy, audio_raw)?;
        let mut key: Option<String> = None;
        let keys = dash
            .get("keys")
            .and_then(Value::as_array)
            .ok_or_else(|| invalid_response("加密 DASH 缺少密钥"))?;
        for item in keys {
            let raw = item.get("key").and_then(Value::as_str).unwrap_or("").trim().to_ascii_lowercase();
            if raw.len() != 32 || !raw.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(invalid_response("加密 DASH 密钥无效"));
            }
            if let Some(existing) = &key {
                if existing != &raw {
                    return Err(MediaError::Custom {
                        code: "UNSUPPORTED".into(),
                        message: "多密钥受保护媒体暂不支持播放".into(),
                        retryable: false,
                    });
                }
            } else {
                key = Some(raw);
            }
        }
        let key = key.ok_or_else(|| invalid_response("加密 DASH 缺少密钥"))?;
        return Ok((audio_url, key));
    }
    if let Some(cenc) = obj.get("cenc").and_then(Value::as_object) {
        let key = cenc.get("key").and_then(Value::as_str).unwrap_or("").trim().to_ascii_lowercase();
        if key.len() != 32 || !key.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "受保护媒体缺少可用解密密钥".into(),
                retryable: false,
            });
        }
        return Ok((String::new(), key));
    }
    Ok((String::new(), String::new()))
}

fn parse_headers(value: Option<&Value>) -> Result<Vec<HttpHeader>> {
    let mut out = Vec::new();
    let mut push = |name: &str, value: &str| -> Result<()> {
        let name = name.trim();
        let value = value.trim();
        if name.is_empty()
            || name.len() > 64
            || !name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
            || value.len() > 4096
            || value.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0)
        {
            return Err(invalid_response("请求头格式无效"));
        }
        if out.len() >= 32 {
            return Err(invalid_response("请求头过多"));
        }
        out.push(HttpHeader { name: name.to_string(), value: value.to_string() });
        Ok(())
    };
    match value {
        None | Some(Value::Null) => Ok(out),
        Some(Value::Array(list)) => {
            for item in list {
                let Some(obj) = item.as_object() else { continue };
                let name = obj.get("name").and_then(Value::as_str).unwrap_or("");
                let value = obj.get("value").and_then(Value::as_str).unwrap_or("");
                push(name, value)?;
            }
            Ok(out)
        }
        Some(Value::Object(map)) => {
            for (name, val) in map {
                if let Some(text) = val.as_str() {
                    push(name, text)?;
                } else if let Some(number) = val.as_number() {
                    push(name, &number.to_string())?;
                }
            }
            Ok(out)
        }
        Some(_) => Err(invalid_response("请求头格式无效")),
    }
}

fn programme_time(obj: &Map<String, Value>, ms_key: &str, sec_key: &str) -> Option<i64> {
    let raw = obj
        .get(ms_key)
        .and_then(Value::as_i64)
        .or_else(|| obj.get(sec_key).and_then(Value::as_i64))?;
    if raw <= 0 {
        return None;
    }
    Some(if raw < 100_000_000_000 { raw.saturating_mul(1000) } else { raw })
}

fn kind_from_str(raw: &str, schema: i64) -> MediaKind {
    match raw.to_ascii_lowercase().as_str() {
        "movie" => MediaKind::Movie,
        "series" | "tv" => MediaKind::Series,
        "season" => MediaKind::Season,
        "episode" => MediaKind::Episode,
        "folder" | "directory" => MediaKind::Folder,
        "collection" if schema == protocol::SCHEMA_V2 => MediaKind::Collection,
        "channel" | "live" if schema == protocol::SCHEMA_V2 => MediaKind::Channel,
        "programme" | "program" if schema == protocol::SCHEMA_V2 => MediaKind::Programme,
        // v1 的存量源继续沿用旧视图，避免一次协议升级改写既有页面。
        "video" | "live" | "channel" => MediaKind::Video,
        _ => MediaKind::Unknown,
    }
}

/// 已知类型的线上名；Unknown 不入 ID，保持旧编码兼容。
fn kind_wire(kind: MediaKind) -> Option<&'static str> {
    match kind {
        MediaKind::Movie => Some("movie"),
        MediaKind::Series => Some("series"),
        MediaKind::Season => Some("season"),
        MediaKind::Episode => Some("episode"),
        MediaKind::Collection => Some("collection"),
        MediaKind::Channel => Some("channel"),
        MediaKind::Programme => Some("programme"),
        MediaKind::Video => Some("video"),
        MediaKind::Folder => Some("folder"),
        MediaKind::Unknown => None,
    }
}

/// v2 把对象类型编进条目 ID：~i.[raw, kind]；旧 ID 仍是 ~i.[raw]。
/// 同一 raw ID 的频道、节目、影片因此不会在收藏、历史和进度里互相覆盖。
fn encode_item_id(raw: &str, kind: MediaKind, schema: i64) -> String {
    match kind_wire(kind).filter(|_| schema == protocol::SCHEMA_V2) {
        Some(wire) => codec::encode("i", &[raw.to_string(), wire.to_string()]),
        None => codec::encode("i", &[raw.to_string()]),
    }
}

/// v2 请求里的条目引用：知道类型时用 `{kind, id}`，旧 ID 或未知类型保持纯字符串。
fn request_ref(raw: &str, kind: MediaKind, schema: i64) -> Value {
    match kind_wire(kind).filter(|_| schema == protocol::SCHEMA_V2) {
        Some(wire) => json!({ "kind": wire, "id": raw }),
        None => json!(raw),
    }
}

// `!` 不属于 base64url。线路选择只影响解析，不产生新的收藏或进度键。
pub(super) fn play_unit(id: &str) -> &str {
    id.split_once('!').map_or(id, |(unit, _)| unit)
}

/// 解码条目 ID，返回原始 ID 与（v2 新 ID 才有的）对象类型。
fn decode_item_id(encoded: &str, schema: i64, message: &str) -> Result<(String, MediaKind)> {
    let (tag, parts) = codec::decode(encoded).map_err(|_| not_found(message))?;
    if tag != "i" || parts.is_empty() || parts.len() > 2 {
        return Err(not_found(message));
    }
    let mut parts = parts;
    let raw = parts.remove(0);
    let kind = parts
        .pop()
        .map(|wire| kind_from_str(&wire, schema))
        .unwrap_or(MediaKind::Unknown);
    Ok((raw, kind))
}

/// 按引用对象自带的 kind 字段编码关联 ID；没有类型时沿用旧编码。
fn encode_ref_id(value: &Value, schema: i64) -> Option<String> {
    let raw = codec::ref_to_string(value)?;
    let kind = codec::ref_kind(value)
        .map(|wire| kind_from_str(&wire, schema))
        .unwrap_or(MediaKind::Unknown);
    Some(encode_item_id(&raw, kind, schema))
}

fn parse_resolution(name: &str) -> Option<String> {
    let lower = name.to_ascii_lowercase();
    for candidate in ["4320p", "2160p", "1440p", "1080p", "720p", "576p", "480p", "4k", "8k"] {
        if lower.contains(candidate) {
            return Some(candidate.to_ascii_uppercase());
        }
    }
    None
}

fn invalid_response(message: &str) -> MediaError {
    MediaError::Custom {
        code: "INVALID_RESPONSE".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn not_found(message: &str) -> MediaError {
    MediaError::Custom {
        code: "NOT_FOUND".into(),
        message: message.to_string(),
        retryable: false,
    }
}

fn unsupported_protocol(method: &str) -> MediaError {
    MediaError::Custom {
        code: "UNSUPPORTED".into(),
        message: format!("这个自定义源不支持协议方法 {}", method.chars().take(64).collect::<String>()),
        retryable: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn v2_item_ids_carry_object_kind_and_legacy_ids_still_decode() {
        let channel = encode_item_id("news", MediaKind::Channel, protocol::SCHEMA_V2);
        let programme = encode_item_id("news", MediaKind::Programme, protocol::SCHEMA_V2);
        assert_ne!(channel, programme);
        assert_eq!(
            decode_item_id(&channel, protocol::SCHEMA_V2, "x").unwrap(),
            ("news".to_string(), MediaKind::Channel)
        );
        assert_eq!(
            decode_item_id(&programme, protocol::SCHEMA_V2, "x").unwrap(),
            ("news".to_string(), MediaKind::Programme)
        );

        // 旧 ID 与 v1 编码不变，已存的收藏/进度仍可打开。
        let legacy = codec::encode("i", &["news".into()]);
        assert_eq!(encode_item_id("news", MediaKind::Channel, 1), legacy);
        assert_eq!(
            decode_item_id(&legacy, protocol::SCHEMA_V2, "x").unwrap(),
            ("news".to_string(), MediaKind::Unknown)
        );
        assert!(decode_item_id(&codec::encode("l", &["x".into()]), protocol::SCHEMA_V2, "x").is_err());
        assert!(decode_item_id(&codec::encode("i", &["a".into(), "b".into(), "c".into()]), protocol::SCHEMA_V2, "x").is_err());
    }

    #[test]
    fn v2_kinds_are_distinct_without_changing_v1() {
        assert_eq!(kind_from_str("collection", protocol::SCHEMA_V2), MediaKind::Collection);
        assert_eq!(kind_from_str("channel", protocol::SCHEMA_V2), MediaKind::Channel);
        assert_eq!(kind_from_str("live", protocol::SCHEMA_V2), MediaKind::Channel);
        assert_eq!(kind_from_str("programme", protocol::SCHEMA_V2), MediaKind::Programme);
        assert_eq!(kind_from_str("video", protocol::SCHEMA_V2), MediaKind::Video);
        assert_eq!(kind_from_str("channel", 1), MediaKind::Video);
        assert_eq!(kind_from_str("live", 1), MediaKind::Video);
        assert_eq!(kind_from_str("collection", 1), MediaKind::Unknown);
    }

    #[test]
    fn validates_schema_capabilities_and_methods() {
        let def = json!({
            "schema": 1, "id": "dvplayer.example", "name": "示例", "version": "1.0.0",
            "publisher": "dvplayer", "capabilities": ["http", "crypto", "storage"],
            "libraries": {"__fn": true}, "list": {"__fn": true}, "search": {"__fn": true},
            "detail": {"__fn": true}, "children": {"__fn": true}, "play": {"__fn": true}
        });
        let parsed = parse_definition(&def).unwrap();
        assert_eq!(parsed.schema, 1);
        assert_eq!(parsed.revision, 1);
        assert!(!parsed.has_home);
        assert!(!parsed.has_filters);
        assert!(!parsed.has_image);
        assert!(parsed.unsupported.is_empty());
        assert!(parsed.has_media_playlist == false);

        let mut newer_schema = def.clone();
        newer_schema["schema"] = json!(2);
        newer_schema["features"] = json!(["libraries", "list", "detail", "play"]);
        newer_schema["permissions"] = json!({
            "domains": [], "mediaDomains": [], "imageDomains": [], "capabilities": ["http"]
        });
        let parsed_newer = parse_definition(&newer_schema).unwrap();
        assert_eq!(parsed_newer.schema, 2);
        assert_eq!(parsed_newer.revision, 1);

        let mut unknown_cap = def.clone();
        unknown_cap["capabilities"] = json!(["http", "filesystem"]);
        let parsed_unknown = parse_definition(&unknown_cap).unwrap();
        assert!(parsed_unknown.unsupported.iter().any(|s| s.contains("未识别的能力")));

        let cenc = json!({
            "schema": 1, "id": "dvplayer.cenc", "name": "加密", "version": "1",
            "capabilities": ["http", "cenc-mp4"], "libraries":{"__fn":true},"list":{"__fn":true},
            "detail":{"__fn":true},"play":{"__fn":true}
        });
        let parsed = parse_definition(&cenc).unwrap();
        assert!(parsed.unsupported.iter().any(|s| s.contains("CENC")));
    }

    #[test]
    fn recognizes_optional_v2_methods_and_rejects_unsupported_protocol_calls() {
        let def = json!({
            "schema": 2, "revision": 7, "id": "dvplayer.v2", "name": "V2", "version": "1",
            "features": ["libraries", "list", "detail", "play", "home", "filters", "image"],
            "permissions": {"domains": [], "mediaDomains": [], "imageDomains": [], "capabilities": ["http"]},
            "libraries": {"__fn": true}, "list": {"__fn": true},
            "detail": {"__fn": true}, "play": {"__fn": true},
            "home": {"__fn": true}, "filters": {"__fn": true}, "image": {"__fn": true}
        });
        let parsed = parse_definition(&def).unwrap();
        assert_eq!(parsed.revision, 7);
        assert!(parsed.has_home);
        assert!(parsed.has_filters);
        assert!(parsed.has_image);

        let state = Arc::new(Mutex::new(InstanceState::default()));
        let script = JsInstance::new(crate::custom::js::ScriptKind::DvPlayer, Vec::new(), state.clone());
        // 版本校验先于请求校验：请求形状的断言必须用当前支持的 revision。
        let mut supported = parsed.clone();
        supported.revision = protocol::REVISION_V2;
        supported.permissions.required_unsupported.clear();
        let adapter = DvPlayerAdapter::new(
            supported,
            script,
            AssetManifest::default(),
            state,
            "dvplayer.v2".into(),
            String::new(),
            String::new(),
        );
        for method in ["search", "children", "programmes", "resolveMeta", "unknown"] {
            let err = adapter.call_protocol(method, json!({})).unwrap_err();
            assert!(matches!(&err, MediaError::Custom { code, .. } if code == "UNSUPPORTED"), "{method}: {err}");
        }
        let err = adapter.call_protocol("home", Value::Null).unwrap_err();
        assert!(matches!(&err, MediaError::Custom { code, .. } if code == "INVALID_REQUEST"));

        let future_state = Arc::new(Mutex::new(InstanceState::default()));
        let future = DvPlayerAdapter::new(
            parsed,
            JsInstance::new(crate::custom::js::ScriptKind::DvPlayer, Vec::new(), future_state.clone()),
            AssetManifest::default(),
            future_state,
            "dvplayer.v2".into(),
            String::new(),
            String::new(),
        );
        let err = future.call_protocol("home", json!({})).unwrap_err();
        assert!(matches!(&err, MediaError::Custom { code, .. } if code == "UNSUPPORTED"));
    }

    #[test]
    fn cenc_playback_returns_audio_track_and_single_clear_key() {
        let policy = NetworkPolicy::new(Vec::new(), false, String::new()).with_public_hosts();
        let key = "00112233445566778899aabbccddeeff";
        let obj = json!({
            "cencDash": {
                "type": "cenc-dash",
                "keys": [{"kid": "kid1", "key": key}],
                "video": {"url": "https://example.com/v.mp4"},
                "audio": {"url": "https://example.com/a.mp4"}
            }
        });
        let parsed = cenc_playback(obj.as_object().unwrap(), &policy).unwrap();
        assert_eq!(parsed.0, "https://example.com/a.mp4");
        assert_eq!(parsed.1, key);

        let cenc = json!({"cenc": {"type": "cenc-mp4", "key": key}});
        let parsed = cenc_playback(cenc.as_object().unwrap(), &policy).unwrap();
        assert!(parsed.0.is_empty());
        assert_eq!(parsed.1, key);

        let multi = json!({
            "cencDash": {
                "keys": [{"key": key}, {"key": "ffeeddccbbaa99887766554433221100"}],
                "audio": {"url": "https://example.com/a.mp4"}
            }
        });
        let err = cenc_playback(multi.as_object().unwrap(), &policy).unwrap_err();
        assert!(matches!(err, MediaError::Custom { ref code, .. } if code == "UNSUPPORTED"));
    }

    /// 进程级 JS 运行时上限为 8，低于本机并行单测线程数；本模块用例串行，避免占满全局名额。
    static RUNTIME_TEST_LOCK: Mutex<()> = Mutex::new(());

    fn v2_adapter(source: &str) -> DvPlayerAdapter {
        let registered =
            crate::custom::js::inspect_registration(source.as_bytes(), Duration::from_secs(5)).unwrap();
        let definition = parse_definition(&registered.definition).unwrap();
        let state = Arc::new(Mutex::new(InstanceState::default()));
        let script = JsInstance::new(
            crate::custom::js::ScriptKind::DvPlayer,
            source.as_bytes().to_vec(),
            state.clone(),
        );
        script.ensure_started().unwrap();
        let manifest = AssetManifest {
            schema: definition.schema,
            revision: definition.revision,
            features: definition.features.clone(),
            permissions: definition.permissions.clone(),
            allowed_hosts: definition.permissions.domains.clone(),
            ..AssetManifest::default()
        };
        DvPlayerAdapter::new(
            definition,
            script,
            manifest,
            state,
            "v2test".into(),
            String::new(),
            String::new(),
        )
    }

    const V2_SCRIPT: &str = r#"
const refId = (value) => (value && typeof value === "object" ? String(value.id || "") : String(value || ""));

dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.v2", name: "合成v2", version: "1",
  features: ["home", "filters", "list", "detail", "children", "image", "play", "resolveMeta"],
  permissions: {
    domains: ["api.example.com"], mediaDomains: ["cdn.example.com"], imageDomains: ["img.example.com"],
    capabilities: ["http"], optionalCapabilities: ["storage"]
  },
  async home(env, req) {
    return { sections: [
      { id: "featured", title: "推荐", kind: "row", moreId: { kind: "list", id: "featured" }, items: [
        { ref: { kind: "movie", id: "m1" }, title: "引用电影", posterPath: "https://img.example.com/a.jpg" },
        { id: "s1", title: "剧集", kind: "series" }
      ] },
      { id: "empty", title: "空栏目", moreId: { kind: "movie", id: "m1" }, items: [] }
    ] };
  },
  async filters(env, req) {
    if (req.scope === "collection-1") {
      return [{ key: "collection", label: "合集筛选", type: "select", options: [
        { value: "one", label: "一" }
      ] }];
    }
    if (req.scope !== undefined) {
      if (req.scope !== "featured" || req.libraryId !== "featured" ||
          !req.filters || req.filters.genre !== "drama") {
        env.fail("INVALID_REQUEST", "筛选范围或条件没有透传");
      }
      return [{ key: "scoped", label: "范围筛选", type: "select", options: [
        { value: "yes", label: "是" }
      ] }];
    }
    return [
      { key: "genre", label: "题材", type: "select", options: [
        { value: "drama", label: "剧情" }, { id: "comedy", label: "喜剧" }
      ] },
      { id: "year", title: "年份", options: [{ value: "2024", label: "2024" }], dependsOn: { key: "genre" } }
    ];
  },
  async list(env, req) {
    if (req.cursor === "next") {
      if (req.sort !== "name" || req.descending !== true) env.fail("INVALID_REQUEST", "列表排序没有透传");
      return { items: [{ id: "m2", title: "游标第二页", kind: "movie" }], page: 2, pageSize: req.pageSize, total: 2, hasMore: false };
    }
    if (req.filters && req.filters.genre === "drama") {
      return { items: [{ id: "m3", title: "筛选结果", kind: "movie" }], page: 1, pageSize: req.pageSize, total: 2, hasMore: true, nextCursor: "next" };
    }
    return { items: [{ id: "m1", title: "第一页", kind: "movie" }], page: req.page, pageSize: req.pageSize, total: 2, hasMore: true, nextCursor: "next" };
  },
  async detail(env, req) {
    if (!req.id || req.id.kind !== "series" || refId(req.id) !== "s1") {
      env.fail("INVALID_REQUEST", "详情引用缺少类型");
    }
    return { id: req.id, title: "详情", kind: "series",
      playItemId: { kind: "episode", id: "e1" }, parentId: { kind: "series", id: "s1" } };
  },
  async resolveMeta(env, req) {
    if (!req.itemId || req.itemId.kind !== "episode" || refId(req.itemId) !== "e1") {
      env.fail("INVALID_REQUEST", "元数据引用缺少类型");
    }
    return { id: { kind: "episode", id: "e1" }, title: "第1集", kind: "episode" };
  },
  async children(env, req) {
    if (!req.id || req.id.kind !== "series" || !req.parentId || req.parentId.kind !== "series" ||
        refId(req.id) !== "s1" || refId(req.parentId) !== "s1" || req.relation !== "seasons") {
      env.fail("INVALID_REQUEST", "分集父引用或关系没有透传");
    }
    if (req.filters && req.filters.line === "B") {
      return { items: [{ id: "eB1", title: "B线第1集", kind: "episode" }], page: 1, pageSize: req.pageSize, total: 1, hasMore: false };
    }
    return { items: [{ id: "e1", title: "第1集", kind: "episode", episodeNumber: 1 }], page: 1, pageSize: req.pageSize, total: 1, hasMore: false };
  },
  async image(env, req) {
    return { url: "https://img.example.com/proxied.jpg", headers: { Referer: "https://demo.example.com/" } };
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const HOME_ONLY_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.homeonly", name: "仅首页", version: "1",
  features: ["home", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async home(env, req) {
    return [{ id: "featured", title: "推荐", items: [
      { id: "h1", title: "首页条目 1", kind: "movie" },
      { id: "h2", title: "首页条目 2", kind: "movie" },
      { id: "h3", title: "首页条目 3", kind: "movie" }
    ] }];
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const LIST_ONLY_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.listonly", name: "仅列表", version: "1",
  features: ["list", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async list(env, req) {
    if (req.libraryId !== undefined) env.fail("INVALID_REQUEST", "默认目录不应透传 libraryId");
    return { items: [{ id: "d1", title: "默认目录条目", kind: "movie" }], page: req.page, pageSize: req.pageSize, total: 1, hasMore: false };
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const DEFAULT_SEARCH_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.defaultsearch", name: "默认目录搜索", version: "1",
  features: ["list", "search", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async list(env, req) {
    return { items: [], hasMore: false };
  },
  async search(env, req) {
    if (req.libraryId !== undefined) env.fail("INVALID_REQUEST", "默认目录不应透传 libraryId");
    if (!req.filters || req.filters.genre !== "drama" || req.cursor !== "c1" ||
        req.sort !== "name" || req.descending !== true) {
      env.fail("INVALID_REQUEST", "搜索筛选、排序或游标没有透传");
    }
    return { items: [{ id: "d1", title: "默认目录搜索", kind: "movie" }], hasMore: false };
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const BAD_PAGINATION_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.badpagination", name: "非法分页", version: "1",
  features: ["list", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async list(env, req) {
    if (!req.cursor) {
      return { items: [{ id: "first", title: "第一页", kind: "movie" }], nextCursor: req.filters.mode };
    }
    if (req.cursor === "repeat") {
      return { items: [{ id: "x", title: "重复游标", kind: "movie" }], hasMore: true, nextCursor: "repeat" };
    }
    if (req.cursor === "duplicate") {
      return { items: [{ id: "x", title: "第一条", kind: "movie" }, { id: "x", title: "重复条目", kind: "movie" }], hasMore: false };
    }
    if (req.cursor === "empty") {
      return { items: [], hasMore: true, nextCursor: "next" };
    }
    if (req.cursor === "stalled") {
      return { items: [{ id: "x", title: "游标丢失", kind: "movie" }], hasMore: true };
    }
    if (req.cursor === "contradiction") {
      return { items: [{ id: "x", title: "状态矛盾", kind: "movie" }], hasMore: false, nextCursor: "next" };
    }
    return { items: [], hasMore: false };
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const BAD_RESPONSE_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.bad", name: "非法响应", version: "1",
  features: ["list", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async list(env, req) {
    return { items: [{ id: "x" }] };
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const FUTURE_REVISION_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 99, id: "dvplayer.test.future", name: "未来版本", version: "1",
  features: ["home", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async home(env, req) {
    return [{ id: "featured", title: "推荐", items: [] }];
  },
  async play(env, req) {
    if (!req.itemId || req.itemId.kind !== "episode" || refId(req.itemId) !== "e1") {
      env.fail("INVALID_REQUEST", "播放引用缺少类型");
    }
    return { itemId: req.itemId, sources: [{ id: "main", name: "线路", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    #[test]
    fn v2_home_and_filters_map_sections_and_options() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(V2_SCRIPT);
        let feed = adapter.home().unwrap();
        assert_eq!(feed.sections.len(), 2);
        let featured = &feed.sections[0];
        assert_eq!(featured.id, codec::encode("l", &["featured".into()]));
        assert_eq!(featured.title, "推荐");
        assert_eq!(
            featured.more_id.as_deref(),
            Some(codec::encode("l", &["featured".into()]).as_str())
        );
        assert_eq!(
            feed.sections[1].more_id.as_deref(),
            Some(codec::encode("i", &["m1".into(), "movie".into()]).as_str())
        );
        assert_eq!(featured.items.len(), 2);
        assert_eq!(
            featured.items[0].id,
            codec::encode("i", &["m1".into(), "movie".into()])
        );
        assert_eq!(featured.items[0].kind, MediaKind::Movie);
        assert_eq!(
            featured.items[0].poster_path.as_deref(),
            Some("https://img.example.com/a.jpg")
        );
        assert_eq!(featured.items[1].kind, MediaKind::Series);

        let libraries = adapter.libraries().unwrap();
        assert_eq!(libraries.len(), 2);
        assert_eq!(libraries[0].id, featured.id);
        assert_eq!(libraries[0].title, "推荐");

        let filters = adapter.filters().unwrap();
        assert_eq!(filters.len(), 2);
        assert_eq!(filters[0].key, "genre");
        assert_eq!(filters[0].label, "题材");
        assert_eq!(filters[0].kind, "select");
        assert_eq!(filters[0].options.len(), 2);
        assert_eq!(filters[0].options[1].value, "comedy");
        assert_eq!(filters[1].key, "year");
        assert_eq!(filters[1].label, "年份");
        assert_eq!(filters[1].depends_on.as_deref(), Some("genre"));
        assert_eq!(featured.more_target.as_deref(), Some("list"));
        assert_eq!(feed.sections[1].more_target.as_deref(), Some("item"));

        let scoped_query = ListQuery {
            filters: BTreeMap::from([("genre".to_string(), json!("drama"))]),
            ..ListQuery::default()
        };
        let scoped = adapter.filters_scoped(Some(&featured.id), &scoped_query).unwrap();
        assert_eq!(scoped.len(), 1);
        assert_eq!(scoped[0].key, "scoped");
        assert_eq!(scoped[0].options[0].value, "yes");
        let collection_scope = codec::encode("i", &["collection-1".into(), "collection".into()]);
        let collection_filters = adapter
            .filters_scoped(Some(&collection_scope), &ListQuery::default())
            .unwrap();
        assert_eq!(collection_filters[0].key, "collection");
    }

    #[test]
    fn v2_items_forward_filters_and_cursor_and_decode_reference_ids() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(V2_SCRIPT);
        let library = codec::encode("l", &["featured".into()]);
        let query = ListQuery {
            filters: BTreeMap::from([("genre".to_string(), json!("drama"))]),
            sort: Some("name".into()),
            descending: true,
            ..ListQuery::default()
        };
        let paged = adapter.items(&library, 1, 30, &query).unwrap();
        assert_eq!(paged.items.len(), 1);
        assert_eq!(paged.items[0].title, "筛选结果");
        assert!(paged.has_more());
        let cursor_query = ListQuery {
            cursor: Some(paged.next_cursor.unwrap()),
            ..query
        };
        let second = adapter.items(&library, 2, 30, &cursor_query).unwrap();
        assert_eq!(second.items[0].title, "游标第二页");
        assert!(!second.has_more());
        assert_eq!(second.next_cursor, None);

        let parent = codec::encode("i", &["s1".into(), "series".into()]);
        let line_b = ListQuery {
            filters: BTreeMap::from([("line".to_string(), json!("B"))]),
            ..ListQuery::default()
        };
        let episodes = adapter.children(&parent, 1, 30, &line_b).unwrap();
        assert_eq!(episodes.items[0].title, "B线第1集");

        let detail = adapter.detail(&parent).unwrap();
        assert_eq!(
            detail.play_item_id.as_deref(),
            Some(codec::encode("i", &["e1".into(), "episode".into()]).as_str())
        );
        assert_eq!(detail.parent_id.as_deref(), Some(parent.as_str()));
        let metadata = adapter
            .resolve_meta(detail.play_item_id.as_deref().unwrap())
            .unwrap()
            .expect("resolveMeta 应返回条目");
        assert_eq!(metadata.title, "第1集");
        let plan = adapter
            .play_plan(detail.play_item_id.as_deref().unwrap())
            .unwrap();
        assert_eq!(plan.source.url, "https://cdn.example.com/v.m3u8");
    }

    #[test]
    fn v2_cursor_is_scoped_and_retry_returns_same_page() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(V2_SCRIPT);
        let library = codec::encode("l", &["featured".into()]);
        let mut query = ListQuery {
            sort: Some("name".into()),
            descending: true,
            ..ListQuery::default()
        };
        query.cursor = adapter.items(&library, 1, 30, &query).unwrap().next_cursor;
        let other = codec::encode("l", &["other".into()]);
        adapter.items(&other, 1, 30, &ListQuery { cursor: None, ..query.clone() }).unwrap();
        for (scope, size) in [(&other, 30), (&library, 20)] {
            assert!(matches!(
                adapter.items(scope, 2, size, &query),
                Err(MediaError::Custom { code, .. }) if code == "INVALID_REQUEST"
            ));
        }
        let page = adapter.items(&library, 2, 30, &query).unwrap();
        let retry = adapter.items(&library, 2, 30, &query).unwrap();
        assert_eq!(page.items[0].id, retry.items[0].id);
        assert!(!retry.has_more());
    }

    #[test]
    fn v2_line_selection_keeps_unit_and_never_falls_back() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(r#"
            dvplayer.registerSource({
              schema:2, revision:1, id:"test.lines", name:"Lines", version:"1",
              features:["libraries","detail","play"],
              permissions:{domains:[],mediaDomains:["cdn.example.com"],imageDomains:[],capabilities:[]},
              libraries:async()=>[],
              detail:async(_,q)=>({id:q.id,title:"Episode",kind:"episode",
                lines:[{id:"a",name:"A"},{id:"b",name:"B"},{id:"gone",name:"Removed"}]}),
              play:async(_,q)=>({sources:[{id:"a",url:"https://cdn.example.com/a"},
                ...(q.lineId==="b" ? [{id:"b",url:"https://cdn.example.com/b"}] : [])]})
            });
        "#);
        let unit = encode_item_id("ep", MediaKind::Episode, protocol::SCHEMA_V2);
        adapter.detail(&unit).unwrap();
        let routes = adapter.versions(&unit);
        assert_eq!(routes.len(), 3);
        let selected = adapter.play_plan(&routes[1].item_id).unwrap();
        assert_eq!(selected.source.url, "https://cdn.example.com/b");
        assert_eq!(selected.source.item_id, unit);
        assert!(adapter.play_plan(&routes[2].item_id).is_err());
    }

    #[test]
    fn v2_library_fallbacks_cover_home_only_and_list_only_sources() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let home_only = v2_adapter(HOME_ONLY_SCRIPT);
        let libraries = home_only.libraries().unwrap();
        assert_eq!(libraries.len(), 1);
        assert_eq!(libraries[0].title, "推荐");
        let first = home_only
            .items(&libraries[0].id, 1, 2, &ListQuery::default())
            .unwrap();
        assert_eq!(first.items.len(), 2);
        assert_eq!(first.items[0].title, "首页条目 1");
        assert_eq!(first.total, 3);
        assert!(first.has_more());
        let second = home_only
            .items(&libraries[0].id, 2, 2, &ListQuery::default())
            .unwrap();
        assert_eq!(second.items.len(), 1);
        assert_eq!(second.items[0].title, "首页条目 3");
        assert_eq!(second.total, 3);
        assert!(!second.has_more());
        let beyond = home_only
            .items(&libraries[0].id, 3, 2, &ListQuery::default())
            .unwrap();
        assert!(beyond.items.is_empty());
        assert_eq!(beyond.total, 3);
        assert!(!beyond.has_more());
        drop(home_only);

        let list_only = v2_adapter(LIST_ONLY_SCRIPT);
        let libraries = list_only.libraries().unwrap();
        assert_eq!(libraries.len(), 1);
        assert_eq!(libraries[0].id, codec::encode("l", &[]));
        let paged = list_only
            .items(&libraries[0].id, 1, 30, &ListQuery::default())
            .unwrap();
        assert_eq!(paged.items[0].title, "默认目录条目");
    }

    #[test]
    fn v2_default_library_search_forwards_filters_and_cursor() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(DEFAULT_SEARCH_SCRIPT);
        let library = codec::encode("l", &[]);
        let options = ListQuery {
            filters: BTreeMap::from([("genre".to_string(), json!("drama"))]),
            cursor: Some("c1".into()),
            sort: Some("name".into()),
            descending: true,
            ..ListQuery::default()
        };
        let paged = adapter.search_library(&library, " 示例 ", 2, 30, &options).unwrap();
        assert_eq!(paged.items.len(), 1);
        assert_eq!(paged.items[0].title, "默认目录搜索");

        let empty = adapter
            .search_library(&library, " ", 1, 30, &ListQuery::default())
            .unwrap();
        assert!(empty.items.is_empty());
    }

    #[test]
    fn v2_rejects_pagination_without_progress() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(BAD_PAGINATION_SCRIPT);
        let library = codec::encode("l", &[]);
        for cursor in ["repeat", "duplicate", "empty", "stalled", "contradiction"] {
            let mut options = ListQuery {
                filters: BTreeMap::from([("mode".into(), json!(cursor))]),
                ..ListQuery::default()
            };
            options.cursor = adapter.items(&library, 1, 30, &options).unwrap().next_cursor;
            let err = adapter.items(&library, 2, 30, &options).unwrap_err();
            assert!(
                matches!(&err, MediaError::Custom { code, .. } if code == "INVALID_RESPONSE"),
                "{cursor}: {err}"
            );
        }
    }

    #[test]
    fn v2_rejects_invalid_responses_and_unsupported_revisions() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(BAD_RESPONSE_SCRIPT);
        let library = codec::encode("l", &[]);
        let err = adapter
            .items(&library, 1, 30, &ListQuery::default())
            .unwrap_err();
        assert!(
            matches!(&err, MediaError::Custom { code, .. } if code == "INVALID_RESPONSE"),
            "{err}"
        );

        drop(adapter);
        let future = v2_adapter(FUTURE_REVISION_SCRIPT);
        let err = future.home().unwrap_err();
        assert!(
            matches!(&err, MediaError::Custom { code, .. } if code == "UNSUPPORTED"),
            "{err}"
        );
    }

    #[test]
    fn v2_declarations_separate_permissions_and_required_failures() {
        let definition = || json!({
            "schema": 2, "revision": 1, "id": "dvplayer.permissions", "name": "权限", "version": "1",
            "features": ["libraries", "list", "detail", "play"],
            "permissions": {
                "domains": ["api.example.com"], "mediaDomains": ["cdn.example.com"],
                "imageDomains": ["img.example.com"], "capabilities": ["http"]
            },
            "libraries": {"__fn": true}, "list": {"__fn": true},
            "detail": {"__fn": true}, "play": {"__fn": true}
        });
        let parsed = parse_definition(&definition()).unwrap();
        assert_eq!(parsed.permissions.domains, vec!["api.example.com"]);
        assert_eq!(parsed.permissions.media_domains, vec!["cdn.example.com"]);
        assert_eq!(parsed.permissions.image_domains, vec!["img.example.com"]);
        assert!(parsed.ensure_supported().is_ok());

        let mut optional = definition();
        optional["permissions"]["optionalCapabilities"] = json!(["future-capability"]);
        let parsed = parse_definition(&optional).unwrap();
        assert!(parsed.permissions.required_unsupported.is_empty());
        assert!(parsed.unsupported.iter().any(|message| message.contains("future-capability")));
        assert!(parsed.ensure_supported().is_ok());

        let mut required = definition();
        required["permissions"]["capabilities"] = json!(["filesystem"]);
        let parsed = parse_definition(&required).unwrap();
        assert!(!parsed.permissions.required_unsupported.is_empty());
        assert!(parsed.ensure_supported().is_err());

        let mut missing = definition();
        missing.as_object_mut().unwrap().remove("permissions");
        assert!(parse_definition(&missing).is_err());
        let mut url_host = definition();
        url_host["permissions"]["domains"] = json!(["https://api.example.com"]);
        assert!(parse_definition(&url_host).is_err());
    }

    const MEDIA_SCRIPT: &str = r##"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.media", name: "媒体协议", version: "1",
  features: ["libraries", "play", "media"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http", "media"] },
  libraries: async () => [{ id: "all", title: "全部" }],
  play: async () => ({ sources: [{ id: "main", url: "https://cdn.example.com/v.m3u8" }] }),
  media: {
    playlist: async (env, req) => ({ manifest: "#EXTM3U\n", baseUrl: "https://cdn.example.com/" }),
    request: async (env, req) => ({ url: req.url, headers: { "X-Test": "yes" } })
  }
});
"##;

    #[test]
    fn v2_media_callbacks_use_protocol_validation_and_media_authorization() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(MEDIA_SCRIPT);
        let playlist = adapter.media_playlist(&json!({ "session": "one" })).unwrap();
        assert_eq!(playlist["baseUrl"], "https://cdn.example.com/");
        let (url, headers) = adapter
            .media_request(&json!({}), "https://cdn.example.com/a.ts", &BTreeMap::new())
            .unwrap();
        assert_eq!(url, "https://cdn.example.com/a.ts");
        assert_eq!(headers.get("X-Test").map(String::as_str), Some("yes"));
        assert!(adapter
            .media_request(&json!({}), "https://evil.example.com/a.ts", &BTreeMap::new())
            .is_err());
    }

    #[test]
    fn v2_image_uses_script_response_and_keeps_url_authorization() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(V2_SCRIPT);
        let image = adapter.image_source("https://img.example.com/a.jpg").unwrap();
        assert_eq!(image.url, "https://img.example.com/proxied.jpg");
        assert!(image
            .headers
            .iter()
            .any(|h| h.name == "Referer" && h.value == "https://demo.example.com/"));
        assert!(image.headers.iter().any(|h| h.name == "User-Agent"));
        assert!(adapter.image_source("http://img.example.com/a.jpg").is_err());
        assert!(adapter.clean_url("https://cdn.example.com/not-an-image.jpg").is_none());
    }

    #[test]
    fn image_transform_only_returns_supported_image_data() {
        let spec = json!({"algorithm":"aes-cbc", "padding":"pkcs7",
            "key":"00000000000000000000000000000000", "iv":"00000000000000000000000000000000"});
        let response = json!({"url":"https://img.example.com/image", "decode":spec});
        protocol::validate_response(Method::Image, &response).unwrap();
        for field in ["key", "iv", "padding", "algorithm"] {
            let mut bad = response.clone();
            bad["decode"][field] = json!("invalid");
            assert!(protocol::validate_response(Method::Image, &bad).is_err());
        }
        let seal = |data: &[u8]| crate::custom::crypto::aes(false, "cbc", &[0; 16], &[0; 16], data, "pkcs7").unwrap();
        let dir = tempfile::tempdir().unwrap();
        let data_dir = dir.path().to_string_lossy().to_string();
        assert!(inline_image(&data_dir, "bad", &spec, &seal(b"<html>")).is_err());
        let image = inline_image(&data_dir, "ok", &spec, &seal(b"\xff\xd8\xff")).unwrap();
        assert!(image.url.starts_with("file://"), "{}", image.url);
        assert!(image.headers.is_empty());
        let local = url::Url::parse(&image.url).unwrap().to_file_path().unwrap();
        assert_eq!(std::fs::read(local).unwrap(), &[0xff, 0xd8, 0xff]);
        // 同一键第二次直接命中文件，不再解密。
        let again = inline_image(&data_dir, "ok", &spec, &seal(b"<html>")).unwrap();
        assert_eq!(again.url, image.url);
    }

    #[test]
    fn v2_runtime_capabilities_are_enforced_per_capability() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let script = r##"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.caps", name: "能力边界", version: "1",
  features: ["libraries", "home", "filters", "list", "play", "programmes", "media"],
  permissions: {
    domains: ["api.example.com"], mediaDomains: ["cdn.example.com"], imageDomains: [],
    capabilities: [], optionalCapabilities: ["storage"]
  },
  libraries: async () => { await dvplayer.store.get("x"); return []; },
  home: async () => { dvplayer.crypto.random(4); return []; },
  filters: async (env) => { env.html.load("<html></html>"); return []; },
  list: async (env) => { await env.http.get("https://api.example.com/"); return { items: [], hasMore: false }; },
  play: async () => ({ sources: [{ id: "main", url: "https://cdn.example.com/v.m3u8" }] }),
  programmes: async () => ({ items: [] }),
  media: {
    playlist: async () => ({ manifest: "#EXTM3U\n" }),
    request: async (env, req) => ({ url: req.url })
  }
});
"##;
        let adapter = v2_adapter(script);
        assert!(adapter.libraries().is_ok());

        let expect_not_allowed = |label: &str, result: Result<()>| {
            let error = result.unwrap_err();
            assert!(
                matches!(&error, MediaError::Custom { code, .. } if code == "NOT_ALLOWED"),
                "{label}: {error}"
            );
        };
        expect_not_allowed("crypto", adapter.home().map(|_| ()));
        expect_not_allowed("html", adapter.filters().map(|_| ()));
        let library = codec::encode("l", &[]);
        expect_not_allowed(
            "http",
            adapter.items(&library, 1, 30, &ListQuery::default()).map(|_| ()),
        );
        let channel = codec::encode("i", &["news".into(), "channel".into()]);
        expect_not_allowed("live", adapter.live_programmes(&channel, false).map(|_| ()));
        expect_not_allowed("media", adapter.media_playlist(&json!({})).map(|_| ()));
    }

    const SHORT_CURSOR_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.shortcursor", name: "短游标页", version: "1",
  features: ["list", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async list(env, req) {
    if (req.cursor === "next") {
      return { items: [{ id: "m3", title: "最后一页", kind: "movie" }], hasMore: false };
    }
    return { items: [
      { id: "m1", title: "第一页一", kind: "movie" },
      { id: "m2", title: "第一页二", kind: "movie" }
    ], hasMore: true, nextCursor: "next" };
  },
  async play(env, req) {
    return { sources: [{ id: "main", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const CYCLE_FILTER_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.cyclefilter", name: "循环筛选", version: "1",
  features: ["home", "filters", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http"] },
  async home(env, req) { return []; },
  async filters(env, req) {
    return [
      { key: "a", label: "A", dependsOn: { key: "b" }, options: [] },
      { key: "b", label: "B", dependsOn: { key: "a" }, options: [] }
    ];
  },
  async play(env, req) {
    return { sources: [{ id: "main", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    const PROGRAMMES_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.programmes", name: "节目边界", version: "1",
  features: ["home", "programmes", "play"],
  permissions: { domains: [], mediaDomains: ["cdn.example.com"], imageDomains: [], capabilities: ["http", "live"] },
  async home(env, req) { return []; },
  async programmes(env, req) {
    if (!req.channelId || req.channelId.kind !== "channel" || req.channelId.id !== "news") {
      env.fail("INVALID_REQUEST", "频道引用缺少类型");
    }
    const now = Date.now();
    return { items: [
      { id: "future", title: "未来", startMs: now + 60000, endMs: now + 120000,
        canCatchup: true, playItemId: { kind: "programme", id: "future" } },
      { id: "false-current", title: "误标当前", startMs: now + 60000, endMs: now + 120000,
        current: true, canCatchup: true, playItemId: { kind: "programme", id: "false-current" } },
      { id: "current", title: "正在播", startMs: now - 1000, endMs: now + 60000,
        canCatchup: true, playItemId: { kind: "programme", id: "current" } },
      { id: "ended", title: "可回看", startMs: now - 120000, endMs: now - 60000,
        canCatchup: true, playItemId: { kind: "programme", id: "ended" } },
      { id: "no-id", title: "无播放单元", startMs: now - 120000, endMs: now - 60000,
        canCatchup: true }
    ] };
  },
  async play(env, req) {
    return { sources: [{ id: "main", url: "https://cdn.example.com/v.m3u8" }] };
  }
});
"#;

    #[test]
    fn v2_script_calls_use_api_policy_and_media_urls_use_media_policy() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(V2_SCRIPT);
        let play = adapter.protocol_policy(Method::Play);
        assert!(play.allows_host("api.example.com"));
        assert!(play.allows_host("cdn.example.com"));
        for method in [Method::Programmes, Method::ResolveMeta] {
            let policy = adapter.protocol_policy(method);
            assert!(policy.allows_host("api.example.com"), "{method:?}</method:>");
            assert!(!policy.allows_host("cdn.example.com"), "{method:?}");
        }
        let media = adapter.media_policy();
        assert!(media.allows_host("cdn.example.com"));
        assert!(!media.allows_host("api.example.com"));
    }

    #[test]
    fn v2_cursor_pages_do_not_fabricate_total() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(SHORT_CURSOR_SCRIPT);
        let library = codec::encode("l", &[]);
        let first = adapter.items(&library, 1, 30, &ListQuery::default()).unwrap();
        assert_eq!(first.total, -1);
        assert_eq!(first.items.len(), 2);

        let query = ListQuery { cursor: Some(first.next_cursor.unwrap()), ..ListQuery::default() };
        let second = adapter.items(&library, 2, 30, &query).unwrap();
        assert_eq!(second.total, -1);
        assert_eq!(second.items.len(), 1);
        assert!(!second.has_more());
    }

    #[test]
    fn v2_rejects_cyclic_filter_dependencies() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(CYCLE_FILTER_SCRIPT);
        let error = adapter.filters().unwrap_err();
        assert!(
            matches!(&error, MediaError::Custom { code, .. } if code == "INVALID_RESPONSE"),
            "{error}"
        );
    }

    #[test]
    fn v2_programmes_expose_catchup_only_for_ended_playable_items() {
        let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let adapter = v2_adapter(PROGRAMMES_SCRIPT);
        let channel = encode_item_id("news", MediaKind::Channel, protocol::SCHEMA_V2);
        let programmes = adapter.live_programmes(&channel, false).unwrap();
        let by_title = |title: &str| programmes.iter().find(|programme| programme.title == title).unwrap();

        let future = by_title("未来");
        assert!(!future.can_catchup);
        assert!(!future.is_live);
        assert!(future.play_item_id.is_none());
        let false_current = by_title("误标当前");
        assert!(!false_current.is_live);
        assert!(!false_current.can_catchup);
        assert!(false_current.play_item_id.is_none());
        let current = by_title("正在播");
        assert!(current.is_live);
        assert!(!current.can_catchup);
        assert!(current.play_item_id.is_none());
        let ended = by_title("可回看");
        assert!(!ended.is_live);
        assert!(ended.can_catchup);
        assert_eq!(
            ended.play_item_id.as_deref(),
            Some(encode_item_id("ended", MediaKind::Programme, protocol::SCHEMA_V2).as_str())
        );
        let no_id = by_title("无播放单元");
        assert!(!no_id.can_catchup);
        assert!(no_id.play_item_id.is_none());
    }

    #[test]
    fn v2_rejects_invalid_version_types_and_unimplemented_declarations() {
        let definition = || json!({
            "schema": 2, "revision": 1, "id": "dvplayer.version", "name": "版本", "version": "1",
            "features": ["home", "play"],
            "permissions": { "domains": [], "mediaDomains": ["cdn.example.com"], "imageDomains": [], "capabilities": ["http"] },
            "home": {"__fn": true}, "play": {"__fn": true}
        });
        let mut schema = definition();
        schema["schema"] = json!("2");
        assert!(parse_definition(&schema).is_err());
        let mut revision = definition();
        revision["revision"] = json!("99");
        assert!(parse_definition(&revision).is_err());

        let mut missing = definition();
        missing["features"] = json!(["home", "search", "play"]);
        let parsed = parse_definition(&missing).unwrap();
        assert!(parsed.permissions.required_unsupported.iter().any(|message| message.contains("search")));
        assert!(parsed.ensure_supported().is_err());
    }
}
