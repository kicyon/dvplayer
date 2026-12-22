//! 已有 DVPlayer 单文件 JS 源的宿主适配。
//!
//! 契约（参考 `docs/architecture.md`）：
//! `dvplayer.registerSource({schema:1,id,name,version,publisher,capabilities,libraries,list,search,detail,children,play,media})`；
//! 方法收到 `env.settings` 与请求对象；`http.request` 为 Promise，二进制走 Base64；
//! 存储按实例隔离；`media.playlist/media.request` 仅在有动态清单/分片时使用。

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde_json::{json, Map, Value};

use crate::custom::codec;
use crate::custom::js::{JsInstance, NORMAL_TIMEOUT, PLAY_TIMEOUT, PROBE_TIMEOUT};
use crate::custom::net::{self, CancelToken, NetworkPolicy};
use crate::custom::store::{
    AssetManifest, FieldOption, InstanceState, ItemMeta, SettingsField,
};
use crate::error::{MediaError, Result};
use crate::models::{
    HttpHeader, ImageSource, ListQuery, LiveProgramme, MediaDetail, MediaItem, MediaKind,
    MediaLibrary, Paged, PlaySource,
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
    pub id: String,
    pub name: String,
    pub version: String,
    pub publisher: String,
    pub description: String,
    pub capabilities: Vec<String>,
    pub unsupported: Vec<String>,
    pub settings_fields: Vec<SettingsField>,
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

pub fn parse_definition(def: &Value) -> Result<DvPlayerDefinition> {
    let obj = def.as_object().ok_or_else(|| def_error("DVPlayer 源定义不是对象"))?;
    let schema = obj.get("schema").and_then(Value::as_i64).unwrap_or(0);
    if schema != 1 {
        return Err(MediaError::Custom {
            code: "UNSUPPORTED_PROTOCOL".into(),
            message: format!("不支持的 DVPlayer 源 schema：{schema}（仅支持 1）"),
            retryable: false,
        });
    }
    let id = required_text(obj.get("id"), "id")?;
    let name = required_text(obj.get("name"), "name")?;
    let version = obj.get("version").and_then(codec::scalar_to_string).unwrap_or_else(|| "0".into());
    let publisher = obj.get("publisher").and_then(Value::as_str).unwrap_or("").chars().take(128).collect::<String>();
    let description = obj.get("description").and_then(Value::as_str).unwrap_or("").chars().take(512).collect::<String>();
    if id.len() > 128 || name.len() > 128 || version.len() > 64 {
        return Err(def_error("DVPlayer 定义字段过长"));
    }

    let mut capabilities = Vec::new();
    let mut unsupported = Vec::new();
    if let Some(list) = obj.get("capabilities") {
        let array = list.as_array().ok_or_else(|| def_error("capabilities 必须是数组"))?;
        if array.len() > 32 {
            return Err(def_error("capabilities 条目过多"));
        }
        for item in array {
            let Some(text) = item.as_str() else {
                return Err(def_error("capabilities 只能包含字符串"));
            };
            if !matches!(text, "http" | "crypto" | "storage" | "media" | "html" | "live" | "cenc-mp4" | "cenc-dash") {
                return Err(def_error(&format!("未知能力：{text}")));
            }
            if !capabilities.iter().any(|c| c == text) {
                capabilities.push(text.to_string());
            }
        }
    }
    if capabilities.iter().any(|c| c == "cenc-mp4" || c == "cenc-dash") {
        unsupported.push("CENC（cenc-mp4 / cenc-dash）：仅支持源提供 ClearKey 的单密钥媒体".into());
    }
    let has_libraries = is_fn(obj.get("libraries"));
    let has_list = is_fn(obj.get("list"));
    let has_detail = is_fn(obj.get("detail"));
    let has_play = is_fn(obj.get("play"));
    let has_search = is_fn(obj.get("search"));
    let has_children = is_fn(obj.get("children"));
    if !has_libraries || !has_list || !has_detail || !has_play {
        return Err(def_error("DVPlayer 定义必须提供 libraries / list / detail / play"));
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
    let settings_fields = if let Some(settings) = obj.get("settings") {
        let fields = settings.get("fields").cloned().unwrap_or(Value::Null);
        parse_settings_fields(&fields)?
    } else {
        Vec::new()
    };
    Ok(DvPlayerDefinition {
        schema,
        id,
        name,
        version,
        publisher,
        description,
        capabilities,
        unsupported,
        settings_fields,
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

pub struct DvPlayerAdapter {
    pub definition: DvPlayerDefinition,
    pub script: JsInstance,
    pub manifest: AssetManifest,
    pub state: Arc<Mutex<InstanceState>>,
    pub source_id: String,
    pub proxy: String,
    data_dir: String,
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
            proxy,
            data_dir,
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

    fn policy_with(&self, public_media_hosts: bool) -> NetworkPolicy {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let hosts = crate::custom::store::manifest_hosts(&self.manifest);
        // DVPlayer 源没有 allowHttp 声明；重定向/没有域名声明的请求一律默认 HTTPS，
        // 明文 HTTP 由用户在实例级别确认后放行（manifest.permissions.http 控制）。
        let allow_http = state.allow_http_confirmed && self.manifest.permissions.http;
        let policy = NetworkPolicy::new(hosts, allow_http, self.proxy.clone());
        let policy = if public_media_hosts { policy.with_public_hosts() } else { policy };
        #[cfg(test)]
        let policy = if self.test_loopback { policy.with_loopback() } else { policy };
        policy
    }

    fn policy(&self) -> NetworkPolicy {
        self.policy_with(false)
    }

    /// 播放清单、分片与海报可能是动态 CDN；仍校验协议、私网/回环与解析地址。
    fn media_policy(&self) -> NetworkPolicy {
        self.policy_with(true)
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
        for capability in &self.definition.capabilities {
            map.insert(capability.clone(), Value::Bool(true));
        }
        Value::Object(map)
    }

    fn call_with_policy(&self, method: &str, req: Value, timeout: Duration, policy: NetworkPolicy) -> Result<Value> {
        self.script.call(
            method,
            req,
            self.settings_json(),
            self.capabilities_json(),
            policy,
            CancelToken::new(),
            timeout,
        )
    }

    fn call(&self, method: &str, req: Value, timeout: Duration) -> Result<Value> {
        self.call_with_policy(method, req, timeout, self.policy())
    }

    pub fn probe_libraries(&self) -> Result<()> {
        self.libraries().map(|_| ())
    }

    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        let value = self.call("libraries", json!({}), NORMAL_TIMEOUT)?;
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

    pub fn items(&self, library_id: &str, page: i32, page_size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        let (tag, parts) = codec::decode(library_id)?;
        if tag != "l" || parts.len() != 1 {
            return Err(not_found("媒体库标识无效"));
        }
        let page = page.max(1);
        let page_size = page_size.clamp(1, MAX_ITEMS_PER_PAGE as i32);
        let mut req = Map::new();
        req.insert("libraryId".into(), json!(parts[0]));
        req.insert("page".into(), json!(page));
        req.insert("pageSize".into(), json!(page_size));
        req.insert("refresh".into(), json!(false));
        if let Some(genre) = query.genre.as_deref().filter(|g| !g.is_empty()) {
            req.insert("filters".into(), json!({ "genre": genre }));
        }
        let value = self.call("list", Value::Object(req), NORMAL_TIMEOUT)?;
        self.parse_paged(&value, page, page_size, None)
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
        let value = self.call("search", req, NORMAL_TIMEOUT)?;
        let (items, _, _) = self.parse_paged_parts(&value, 1, 60, None)?;
        Ok(items)
    }

    pub fn search_library(&self, library_id: &str, query: &str, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        if !self.definition.has_search {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持搜索".into(),
                retryable: false,
            });
        }
        let (tag, parts) = codec::decode(library_id)?;
        if tag != "l" || parts.len() != 1 {
            return Err(not_found("媒体库标识无效"));
        }
        let page = page.max(1);
        let page_size = page_size.clamp(1, MAX_ITEMS_PER_PAGE as i32);
        let req = json!({
            "libraryId": parts[0],
            "query": query.trim(),
            "page": page,
            "pageSize": page_size,
        });
        let value = self.call("search", req, NORMAL_TIMEOUT)?;
        self.parse_paged(&value, page, page_size, None)
    }

    fn parse_paged(&self, value: &Value, page: i32, page_size: i32, parent_encoded: Option<String>) -> Result<Paged<MediaItem>> {
        let (items, has_more, total) = self.parse_paged_parts(value, page, page_size, parent_encoded)?;
        Ok(Paged {
            items,
            total: total.unwrap_or_else(|| {
                if has_more {
                    -1
                } else {
                    (page as i64 - 1) * page_size as i64 + 0
                }
            }),
            page,
            page_size,
            has_more: Some(has_more),
        })
    }

    fn parse_paged_parts(
        &self,
        value: &Value,
        page: i32,
        page_size: i32,
        parent_encoded: Option<String>,
    ) -> Result<(Vec<MediaItem>, bool, Option<i64>)> {
        let obj = value.as_object().ok_or_else(|| invalid_response("分页响应不是对象"))?;
        let list = obj.get("items").and_then(Value::as_array).cloned().unwrap_or_default();
        if list.len() > MAX_ITEMS_PER_PAGE {
            return Err(invalid_response("分页条目过多"));
        }
        let mut items = Vec::new();
        for item in &list {
            if let Some(mapped) = self.map_item(item, parent_encoded.as_deref()) {
                items.push(mapped);
            }
        }
        let has_more_explicit = obj.get("hasMore").and_then(Value::as_bool);
        let has_next_cursor = obj
            .get("nextCursor")
            .map(|v| !v.is_null())
            .unwrap_or(false);
        let total_raw = obj.get("total").and_then(Value::as_i64).filter(|n| *n >= 0);
        let has_more = match has_more_explicit {
            Some(flag) => flag || has_next_cursor,
            None if has_next_cursor => true,
            None => match total_raw {
                Some(total) => (page as i64) * (page_size as i64) < total,
                None => false,
            },
        };
        let total = total_raw.or_else(|| {
            if has_more {
                None
            } else {
                Some((page as i64 - 1) * page_size as i64 + items.len() as i64)
            }
        });
        Ok((items, has_more, total))
    }

    fn map_item(&self, value: &Value, parent_encoded: Option<&str>) -> Option<MediaItem> {
        let obj = value.as_object()?;
        let raw_id = codec::scalar_to_string(obj.get("id")?)?;
        if raw_id.len() > 1024 {
            return None;
        }
        let title = obj
            .get("title")
            .and_then(codec::scalar_to_string)
            .filter(|s| !s.is_empty())?;
        let id = codec::encode("i", &[raw_id]);
        let kind = obj
            .get("kind")
            .and_then(Value::as_str)
            .map(kind_from_str)
            .unwrap_or(MediaKind::Unknown);
        let poster = obj
            .get("posterPath")
            .and_then(Value::as_str)
            .and_then(|raw| self.clean_url(raw));
        let backdrop = obj
            .get("backdropPath")
            .and_then(Value::as_str)
            .and_then(|raw| self.clean_url(raw));
        let parent_raw = obj.get("parentId").and_then(codec::scalar_to_string);
        let parent_id = parent_encoded
            .map(|s| s.to_string())
            .or_else(|| parent_raw.filter(|raw| !raw.is_empty()).map(|raw| codec::encode("i", &[raw])));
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
            .and_then(codec::scalar_to_string)
            .map(|raw| codec::encode("i", &[raw]))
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
        let policy = self.media_policy();
        net::authorize_url(&policy, &url).ok()?;
        Some(url)
    }

    pub fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        let (tag, parts) = codec::decode(item_id)?;
        if tag != "i" || parts.len() != 1 {
            return Err(not_found("条目标识无效，请重新打开"));
        }
        let raw_id = &parts[0];
        let req = json!({ "id": raw_id, "itemId": raw_id, "refresh": false });
        let value = self.call("detail", req, NORMAL_TIMEOUT)?;
        let obj = value.as_object().ok_or_else(|| invalid_response("详情响应不是对象"))?;
        let title = obj
            .get("title")
            .and_then(codec::scalar_to_string)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| invalid_response("详情缺少标题"))?;
        let kind = obj.get("kind").and_then(Value::as_str).map(kind_from_str).unwrap_or(MediaKind::Unknown);
        let poster = obj.get("posterPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let backdrop = obj.get("backdropPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let overview = obj.get("overview").and_then(Value::as_str).map(|s| s.chars().take(65536).collect::<String>());
        let episode_count = obj.get("episodeCount").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let local_episode_count = obj.get("localEpisodeCount").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0);
        let play_item_id = obj
            .get("playItemId")
            .and_then(codec::scalar_to_string)
            .map(|raw| codec::encode("i", &[raw]));
        let parent_id = obj.get("parentId").and_then(codec::scalar_to_string).map(|raw| codec::encode("i", &[raw]));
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

    pub fn children(&self, parent_id: &str, page: i32, page_size: i32, _query: &ListQuery) -> Result<Paged<MediaItem>> {
        if !self.definition.has_children {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个自定义源不支持分集".into(),
                retryable: false,
            });
        }
        let (tag, parts) = codec::decode(parent_id)?;
        if tag != "i" || parts.len() != 1 {
            return Err(not_found("父级条目标识无效"));
        }
        let page = page.max(1);
        let page_size = page_size.clamp(1, MAX_ITEMS_PER_PAGE as i32);
        let req = json!({
            "parentId": parts[0],
            "page": page,
            "pageSize": page_size,
            "refresh": false,
        });
        {
            let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
            if !state.meta.contains_key(parent_id) {
                drop(state);
                let _ = self.detail(parent_id);
            }
        }
        let value = self.call("children", req, NORMAL_TIMEOUT)?;
        self.parse_paged(&value, page, page_size, Some(parent_id.to_string()))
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
        let (tag, parts) = codec::decode(channel_id)?;
        if tag != "i" || parts.len() != 1 {
            return Err(not_found("频道标识无效，请重新打开"));
        }
        let raw_channel = &parts[0];
        let value = self.call_with_policy(
            "programmes",
            json!({ "channelId": raw_channel, "id": raw_channel, "refresh": refresh }),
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
            let is_live = obj
                .get("current")
                .or_else(|| obj.get("live"))
                .and_then(Value::as_bool)
                .unwrap_or_else(|| end_ms.map(|end| start_ms <= now && now < end).unwrap_or(false));
            let ended = end_ms.map(|end| end <= now).unwrap_or(false);
            let can_catchup = obj
                .get("canCatchup")
                .or_else(|| obj.get("catchup"))
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let raw_play = obj
                .get("playItemId")
                .or_else(|| obj.get("playId"))
                .and_then(codec::scalar_to_string)
                .filter(|s| !s.is_empty());
            let play_item_id = raw_play.map(|raw| codec::encode("i", &[raw]));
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
                can_catchup: can_catchup && ended,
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
        let (tag, parts) = codec::decode(item_id)?;
        if tag != "i" || parts.len() != 1 {
            return Ok(None);
        }
        let raw_id = &parts[0];
        let value = self.call_with_policy(
            "resolveMeta",
            json!({ "itemId": raw_id, "id": raw_id }),
            NORMAL_TIMEOUT,
            self.media_policy(),
        )?;
        let Some(obj) = value.as_object() else { return Ok(None) };
        let Some(title) = obj.get("title").and_then(codec::scalar_to_string).filter(|s| !s.is_empty()) else {
            return Ok(None);
        };
        let poster_path = obj.get("posterPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let backdrop_path = obj.get("backdropPath").and_then(Value::as_str).and_then(|raw| self.clean_url(raw));
        let series_id = obj.get("seriesId").and_then(codec::scalar_to_string).map(|raw| codec::encode("i", &[raw]));
        let parent_id = obj.get("parentId").and_then(codec::scalar_to_string).map(|raw| codec::encode("i", &[raw]));
        let meta = ItemMeta {
            item_id: item_id.to_string(),
            title,
            kind: obj.get("kind").and_then(Value::as_str).map(kind_from_str).unwrap_or(MediaKind::Episode),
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
        let (tag, parts) = codec::decode(item_id)?;
        if tag != "i" || parts.len() != 1 {
            return Err(not_found("条目标识无效，请重新打开"));
        }
        let raw_id = &parts[0];
        let req = json!({ "itemId": raw_id, "id": raw_id, "purpose": "play" });
        // 播放解析阶段需要访问动态媒体 CDN；仍受媒体策略（HTTPS/私网/回环）约束。
        let value = self.call_with_policy("play", req, PLAY_TIMEOUT, self.media_policy())?;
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
        let mut last_error: Option<MediaError> = None;
        for source in sources {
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
        self.call_with_policy("media.playlist", req, PROBE_TIMEOUT, self.media_policy())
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
        let value = self.call_with_policy("media.request", req, NORMAL_TIMEOUT, self.media_policy())?;
        let obj = value.as_object().ok_or_else(|| invalid_response("媒体回调响应不是对象"))?;
        let out_url = obj.get("url").and_then(Value::as_str).unwrap_or(url).to_string();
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
        let url = net::authorize_url(&self.media_policy(), path.trim())?;
        Ok(ImageSource {
            url,
            headers: net::image_headers(&self.manifest.user_agent),
            proxy: self.proxy.clone(),
            object_id: None,
        })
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

fn kind_from_str(raw: &str) -> MediaKind {
    match raw.to_ascii_lowercase().as_str() {
        "movie" => MediaKind::Movie,
        "series" | "tv" => MediaKind::Series,
        "season" => MediaKind::Season,
        "episode" => MediaKind::Episode,
        "folder" | "directory" => MediaKind::Folder,
        "video" | "live" | "channel" => MediaKind::Video,
        _ => MediaKind::Unknown,
    }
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

#[cfg(test)]
mod tests {
    use super::*;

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
        assert!(parsed.unsupported.is_empty());
        assert!(parsed.has_media_playlist == false);

        let mut bad_schema = def.clone();
        bad_schema["schema"] = json!(2);
        assert!(parse_definition(&bad_schema).unwrap_err().to_string().contains("schema"));

        let mut bad_cap = def.clone();
        bad_cap["capabilities"] = json!(["http", "filesystem"]);
        assert!(parse_definition(&bad_cap).unwrap_err().to_string().contains("未知能力"));

        let cenc = json!({
            "schema": 1, "id": "dvplayer.cenc", "name": "加密", "version": "1",
            "capabilities": ["http", "cenc-mp4"], "libraries":{"__fn":true},"list":{"__fn":true},
            "detail":{"__fn":true},"play":{"__fn":true}
        });
        let parsed = parse_definition(&cenc).unwrap();
        assert!(parsed.unsupported.iter().any(|s| s.contains("CENC")));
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
}
