//! IPTV 订阅、频道、EPG 与播放计划。
//!
//! 全部业务逻辑在三端共用的 core 里：
//! - 订阅解析（M3U / M3U8 / TXT）与频道缓存；
//! - 每个订阅的 UA / Referer / 自定义 Header / 代理；
//! - EPG（XMLTV / DIYP）与优先级（订阅地址 > 源文件 url-tvg > 全局默认）；
//! - 自动刷新、收藏、延迟探测、播放计划。
//!
//! 持久化是 `<dataDir>/iptv.json` 单个文件（原子写），各端只传 dataDir。
//! 订阅 URL 可能带 `userid` / `sign`：界面卡片走 [mask_url]，错误与日志不带地址。

pub mod epg;
pub mod parse;

use std::collections::{BTreeMap, HashSet};
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use url::Url;

use crate::models::HttpHeader;
use crate::sources;

use parse::{Channel, ParsedPlaylist};

const STORE_FILE: &str = "iptv.json";
const DATA_VERSION: u32 = 1;
const DEFAULT_NAME: &str = "直播订阅";
const DEFAULT_REFRESH_MINUTES: u32 = 24 * 60;
const MIN_REFRESH_MINUTES: u32 = 15;
const MAX_REFRESH_MINUTES: u32 = 7 * 24 * 60;
const EPG_CACHE_TTL_MS: i64 = 15 * 60 * 1000;
const MAX_EPG_BYTES: usize = 64 * 1024 * 1024;
const MAX_CHANNEL_VIEW: usize = 5000;
const MAX_PROBE: usize = 32;

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|value| value.as_millis() as i64)
        .unwrap_or(0)
}

// —— 持久化模型 ——

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct EpgCache {
    pub url: String,
    pub fetched_ms: i64,
    pub guide: epg::Guide,
}

impl Default for EpgCache {
    fn default() -> Self {
        Self { url: String::new(), fetched_ms: 0, guide: epg::Guide::default() }
    }
}

/// 一个订阅的配置 + 缓存。字段名直接是各端 DTO 的 `camelCase`。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Subscription {
    pub id: String,
    pub name: String,
    /// 订阅地址：可能含 `userid` / `sign`，只在编辑表单与 core 内使用。
    pub url: String,
    /// 节目单地址（XMLTV / DIYP）。空 = 走源文件 url-tvg / 全局默认。
    pub epg_url: String,
    pub user_agent: String,
    pub referer: String,
    /// 多行 `Name=Value`，原样保存，使用时才解析。
    pub headers: String,
    /// 空 = 跟随系统 / 直连；填写 = 该订阅所有请求走这个代理。
    pub proxy: String,
    /// 这些请求头是否也用于拉取订阅本身（APTV 的「将请求头用于添加配置」）。
    pub headers_for_source: bool,
    pub auto_refresh: bool,
    pub refresh_minutes: u32,
    pub hide_preview: bool,
    pub hide_latency: bool,
    pub hide_logo: bool,
    pub hide_groups: bool,

    // —— 缓存 ——
    /// 源文件里的 `url-tvg`（刷新时记录）。
    pub tvg_url: String,
    pub channels: Vec<Channel>,
    pub groups: Vec<String>,
    pub favorites: Vec<String>,
    pub last_refresh_ms: i64,
    /// `never` / `ready` / `error`。
    pub last_status: String,
    /// 已脱敏的错误文案，不含订阅地址。
    pub last_error: String,
    pub epg_cache: EpgCache,
}

impl Default for Subscription {
    fn default() -> Self {
        Self {
            id: String::new(),
            name: String::new(),
            url: String::new(),
            epg_url: String::new(),
            user_agent: String::new(),
            referer: String::new(),
            headers: String::new(),
            proxy: String::new(),
            headers_for_source: false,
            auto_refresh: true,
            refresh_minutes: DEFAULT_REFRESH_MINUTES,
            hide_preview: false,
            hide_latency: false,
            hide_logo: false,
            hide_groups: false,
            tvg_url: String::new(),
            channels: Vec::new(),
            groups: Vec::new(),
            favorites: Vec::new(),
            last_refresh_ms: 0,
            last_status: "never".to_owned(),
            last_error: String::new(),
            epg_cache: EpgCache::default(),
        }
    }
}

impl Subscription {
    fn clear_cache(&mut self) {
        self.tvg_url.clear();
        self.channels.clear();
        self.groups.clear();
        self.favorites.clear();
        self.last_refresh_ms = 0;
        self.last_status = "never".to_owned();
        self.last_error.clear();
        self.epg_cache = EpgCache::default();
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Data {
    version: u32,
    active_id: String,
    global_epg_url: String,
    subscriptions: Vec<Subscription>,
}

struct Store {
    dir: PathBuf,
    data: Data,
}

impl Store {
    fn open(dir: &Path) -> Result<Self, String> {
        fs::create_dir_all(dir).map_err(|_| "无法创建数据目录".to_string())?;
        let path = dir.join(STORE_FILE);
        let data = if path.exists() {
            let bytes = fs::read(&path).map_err(|_| "无法读取直播订阅数据".to_string())?;
            if bytes.is_empty() {
                Data::default()
            } else {
                match serde_json::from_slice::<Data>(&bytes) {
                    Ok(data) => data,
                    Err(_) => {
                        // 损坏（断电写一半 / 磁盘坏块）：备份原文件再重建空表。
                        // 订阅是用户配置，不该因为缓存文件坏了就让直播功能
                        // 整体报「数据损坏」不可用；备份留作排查证据，
                        // 同名旧备份会被覆盖（只保留最近一份）。
                        let backup = dir.join(format!(
                            "{STORE_FILE}.corrupt-{}",
                            std::time::SystemTime::now()
                                .duration_since(std::time::UNIX_EPOCH)
                                .map(|d| d.as_secs())
                                .unwrap_or(0)
                        ));
                        let _ = fs::rename(&path, &backup);
                        Data::default()
                    }
                }
            }
        } else {
            Data::default()
        };
        let mut data = data;
        data.version = DATA_VERSION;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
        }
        Ok(Self { dir: dir.to_owned(), data })
    }

    fn persist(&self) -> Result<(), String> {
        let path = self.dir.join(STORE_FILE);
        let bytes = serde_json::to_vec(&self.data).map_err(|_| "无法序列化直播订阅".to_string())?;
        let temp = self.dir.join(format!("{STORE_FILE}.tmp"));
        fs::write(&temp, &bytes).map_err(|_| "无法写入直播订阅".to_string())?;
        // 订阅 URL 可能带 userid / sign，请求头可能带令牌：只给当前用户读。
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&temp, fs::Permissions::from_mode(0o600));
        }
        fs::rename(&temp, &path).map_err(|_| "无法保存直播订阅".to_string())?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
        }
        Ok(())
    }

    fn index(&self, id: &str) -> Result<usize, String> {
        self.data
            .subscriptions
            .iter()
            .position(|item| item.id == id)
            .ok_or_else(|| "订阅不存在".to_string())
    }

    fn active_id(&self) -> String {
        if !self.data.active_id.is_empty()
            && self.data.subscriptions.iter().any(|item| item.id == self.data.active_id)
        {
            return self.data.active_id.clone();
        }
        self.data.subscriptions.first().map(|item| item.id.clone()).unwrap_or_default()
    }

    fn save(&mut self, mut input: Subscription) -> Result<SubscriptionSummary, String> {
        input.name = input.name.trim().to_owned();
        if input.name.is_empty() {
            input.name = DEFAULT_NAME.to_owned();
        }
        input.url = input.url.trim().to_owned();
        validate_http(&input.url, "订阅地址")?;
        input.epg_url = input.epg_url.trim().to_owned();
        if !input.epg_url.is_empty() {
            validate_http(&input.epg_url, "节目单地址")?;
        }
        input.proxy = input.proxy.trim().to_owned();
        if !input.proxy.is_empty() && sources::normalize_proxy(&input.proxy).is_none() {
            return Err("代理地址无效".into());
        }
        input.user_agent = sanitize_value(&input.user_agent);
        input.referer = sanitize_value(&input.referer);
        input.headers = normalize_header_text(&input.headers);
        input.refresh_minutes = input.refresh_minutes.clamp(MIN_REFRESH_MINUTES, MAX_REFRESH_MINUTES);

        let existing = if input.id.is_empty() {
            None
        } else {
            self.data.subscriptions.iter().position(|item| item.id == input.id)
        };
        let saved_id;
        if let Some(index) = existing {
            let old = self.data.subscriptions[index].clone();
            saved_id = old.id.clone();
            if old.url == input.url {
                // 地址没变：保留频道 / 收藏 / 刷新状态 / 节目单缓存。
                input.tvg_url = old.tvg_url;
                input.channels = old.channels;
                input.groups = old.groups;
                input.favorites = old.favorites;
                input.last_refresh_ms = old.last_refresh_ms;
                input.last_status = old.last_status;
                input.last_error = old.last_error;
                input.epg_cache = old.epg_cache;
            } else {
                input.clear_cache();
            }
            self.data.subscriptions[index] = input;
        } else {
            input.id = new_id();
            input.clear_cache();
            saved_id = input.id.clone();
            self.data.subscriptions.push(input);
            if self.data.active_id.is_empty() {
                self.data.active_id = self.data.subscriptions[0].id.clone();
            }
        }
        self.persist()?;
        let sub = self
            .data
            .subscriptions
            .iter()
            .find(|sub| sub.id == saved_id)
            .ok_or_else(|| "订阅不存在".to_string())?;
        Ok(self.summary_of(sub))
    }

    fn summary_of(&self, sub: &Subscription) -> SubscriptionSummary {
        SubscriptionSummary::from(sub, sub.id == self.active_id())
    }

    fn list(&self) -> ListView {
        let active = self.active_id();
        ListView {
            active_id: active.clone(),
            global_epg_url: self.data.global_epg_url.clone(),
            subscriptions: self
                .data
                .subscriptions
                .iter()
                .map(|sub| SubscriptionSummary::from(sub, sub.id == active))
                .collect(),
        }
    }

    fn activate(&mut self, id: &str) -> Result<SubscriptionSummary, String> {
        let index = self.index(id)?;
        self.data.active_id = self.data.subscriptions[index].id.clone();
        self.persist()?;
        Ok(self.summary_of(&self.data.subscriptions[index]))
    }

    fn remove(&mut self, id: &str) -> Result<bool, String> {
        let index = self.index(id)?;
        self.data.subscriptions.remove(index);
        if self.data.active_id == id {
            self.data.active_id = self.data.subscriptions.first().map(|item| item.id.clone()).unwrap_or_default();
        }
        self.persist()?;
        Ok(true)
    }

    fn set_global_epg(&mut self, url: &str) -> Result<bool, String> {
        let url = url.trim().to_owned();
        if !url.is_empty() {
            validate_http(&url, "节目单地址")?;
        }
        self.data.global_epg_url = url;
        self.persist()?;
        Ok(true)
    }

    /// 刷新第一段（持锁）：只把订阅配置复制出来，网络 I/O 在锁外做。
    /// 旧实现整段 refresh 持着全局锁跑 30 秒 HTTP，期间列表 / 收藏 / 播放
    /// 全部排队——一个慢订阅能把整个直播页卡死。
    fn refresh_prepare(&self, id: &str) -> Result<Subscription, String> {
        let index = self.index(id)?;
        Ok(self.data.subscriptions[index].clone())
    }

    /// 刷新第二段（持锁）：把锁外抓回来的结果写回。订阅在 I/O 期间被删掉
    /// 就安静丢弃，不复活。
    fn refresh_finish(
        &mut self,
        config: &Subscription,
        outcome: Result<ParsedPlaylist, String>,
    ) -> Result<SubscriptionSummary, String> {
        let Some(index) = self.data.subscriptions.iter().position(|item| item.id == config.id) else {
            return Err("订阅不存在".to_string());
        };
        match outcome {
            Ok(parsed) => {
                {
                    let sub = &mut self.data.subscriptions[index];
                    apply_playlist(sub, parsed);
                    sub.epg_cache = EpgCache::default();
                    sub.last_refresh_ms = now_ms();
                    sub.last_status = "ready".to_owned();
                    sub.last_error.clear();
                }
                self.persist()?;
                Ok(self.summary_of(&self.data.subscriptions[index]))
            }
            Err(error) => {
                let error = sanitize_error(&error);
                {
                    let sub = &mut self.data.subscriptions[index];
                    sub.last_status = "error".to_owned();
                    sub.last_error = error.clone();
                    sub.last_refresh_ms = now_ms();
                }
                let _ = self.persist();
                Err(error)
            }
        }
    }

    /// 到期的订阅 id（auto_refresh 且超过刷新间隔）。锁外逐个刷新用。
    fn due_ids(&self) -> Vec<String> {
        let now = now_ms();
        self.data
            .subscriptions
            .iter()
            .filter(|sub| {
                sub.auto_refresh
                    && (sub.last_refresh_ms == 0
                        || now - sub.last_refresh_ms >= i64::from(sub.refresh_minutes) * 60_000)
            })
            .map(|sub| sub.id.clone())
            .collect()
    }

    fn summaries(&self) -> Vec<SubscriptionSummary> {
        self.data.subscriptions.iter().map(|sub| self.summary_of(sub)).collect()
    }

    /// 单个订阅的摘要：refresh 因「已有刷新在途」被跳过时直接回当前状态。
    fn summary(&self, id: &str) -> Result<SubscriptionSummary, String> {
        let index = self.index(id)?;
        Ok(self.summary_of(&self.data.subscriptions[index]))
    }

    fn channels(&self, id: &str, group: &str, query: &str, favorites_only: bool) -> Result<ChannelsView, String> {
        let sub = &self.data.subscriptions[self.index(id)?];
        let query = query.trim().to_lowercase();
        // 分组计数 / 收藏判断都走哈希表：几万频道时逐条线性比对会卡。
        let mut group_index: std::collections::HashMap<&str, usize> = std::collections::HashMap::new();
        let mut groups: Vec<GroupInfo> = Vec::new();
        for channel in &sub.channels {
            for label in &channel.groups {
                match group_index.get(label.as_str()) {
                    Some(&index) => groups[index].count += 1,
                    None => {
                        group_index.insert(label.as_str(), groups.len());
                        groups.push(GroupInfo { name: label.clone(), count: 1 });
                    }
                }
            }
        }
        let favorites: std::collections::HashSet<&str> =
            sub.favorites.iter().map(String::as_str).collect();
        let mut channels = Vec::new();
        for channel in &sub.channels {
            if !group.is_empty() && !channel.groups.iter().any(|label| label == group) {
                continue;
            }
            if favorites_only && !favorites.contains(channel.id.as_str()) {
                continue;
            }
            if !query.is_empty() {
                let haystack = format!(
                    "{}\n{}\n{}",
                    channel.name.to_lowercase(),
                    channel.tvg_name.as_deref().unwrap_or("").to_lowercase(),
                    channel.tvg_id.as_deref().unwrap_or("").to_lowercase()
                );
                if !haystack.contains(&query) {
                    continue;
                }
            }
            channels.push(ChannelView {
                id: channel.id.clone(),
                name: channel.name.clone(),
                tvg_id: channel.tvg_id.clone(),
                tvg_name: channel.tvg_name.clone(),
                logo: channel.logo.clone(),
                groups: channel.groups.clone(),
                number: channel.number.clone(),
                url_masked: mask_url(&channel.url),
                favorite: favorites.contains(channel.id.as_str()),
            });
            if channels.len() >= MAX_CHANNEL_VIEW {
                break;
            }
        }
        let total = channels.len();
        Ok(ChannelsView { groups, channels, total })
    }

    fn favorite(&mut self, id: &str, channel_id: &str, favorite: bool) -> Result<SubscriptionSummary, String> {
        let index = self.index(id)?;
        if !self.data.subscriptions[index].channels.iter().any(|channel| channel.id == channel_id) {
            return Err("频道不存在".into());
        }
        let sub = &mut self.data.subscriptions[index];
        if favorite {
            if !sub.favorites.iter().any(|known| known == channel_id) {
                sub.favorites.push(channel_id.to_owned());
            }
        } else {
            sub.favorites.retain(|known| known != channel_id);
        }
        self.persist()?;
        Ok(self.summary_of(&self.data.subscriptions[index]))
    }

    /// 节目单第一段（持锁）：解析地址、查缓存。缓存命中直接带结果返回；
    /// 未命中时把订阅配置和地址复制出来，XMLTV 下载在锁外做。
    /// 地址未设置时 `url` 为空、`need_fetch` 为假，第二段直接回空视图。
    fn epg_begin(&self, payload: &EpgPayload) -> Result<EpgSession, String> {
        let index = self.index(&payload.id)?;
        let sub = self.data.subscriptions[index].clone();
        let url = resolve_epg_url(&sub, &self.data.global_epg_url).unwrap_or_default();
        let now = now_ms();
        let cached = !url.is_empty()
            && sub.epg_cache.url == url
            && now - sub.epg_cache.fetched_ms < EPG_CACHE_TTL_MS
            && !sub.epg_cache.guide.is_empty();
        let guide = if cached { Some(sub.epg_cache.guide.clone()) } else { None };
        Ok(EpgSession {
            sub,
            url,
            guide,
            channel_ids: payload.channel_ids.clone(),
        })
    }

    /// 节目单第二段（持锁）：把锁外抓回来的节目单写进缓存并拼出视图。
    /// 订阅在 I/O 期间被删掉就只回视图、不落盘。
    fn epg_end(&mut self, mut session: EpgSession, fetched: Result<epg::Guide, String>) -> EpgView {
        if session.url.is_empty() {
            return EpgView {
                source: String::new(),
                channels: BTreeMap::new(),
                error: Some("未设置节目单地址".to_owned()),
            };
        }
        let now = now_ms();
        let mut source_error = None;
        let guide = if session.guide.is_none() {
            match fetched {
                Ok(mut guide) => {
                    guide.trim(now);
                    if !guide.is_empty() {
                        if let Ok(index) = self.index(&session.sub.id) {
                            self.data.subscriptions[index].epg_cache =
                                EpgCache { url: session.url.clone(), fetched_ms: now, guide: guide.clone() };
                            let _ = self.persist();
                        }
                    }
                    guide
                }
                Err(error) => {
                    source_error = Some(error);
                    epg::Guide::default()
                }
            }
        } else {
            session.guide.take().unwrap_or_default()
        };

        let sub = &session.sub;
        let mut channels = BTreeMap::new();
        for channel_id in session.channel_ids.iter().take(64) {
            let Some(channel) = sub.channels.iter().find(|channel| &channel.id == channel_id) else {
                continue;
            };
            let keys = [
                channel.tvg_id.as_deref().unwrap_or(""),
                channel.tvg_name.as_deref().unwrap_or(""),
                channel.name.as_str(),
            ];
            let programmes = guide
                .lookup(&keys)
                .into_iter()
                .filter(|item| item.start_ms >= now - 60 * 60 * 1000 && item.start_ms <= now + 24 * 60 * 60 * 1000)
                .take(8)
                .map(|item| ProgrammeView {
                    title: item.title,
                    description: item.description,
                    start_ms: item.start_ms,
                    end_ms: item.end_ms,
                })
                .collect::<Vec<_>>();
            if !programmes.is_empty() {
                channels.insert(channel.id.clone(), programmes);
            }
        }
        EpgView { source: mask_url(&session.url), channels, error: source_error }
    }

    /// 测速第一段（持锁）：把要探测的目标复制出来，TCP 探测在锁外跑。
    fn probe_targets(&self, id: &str, channel_ids: &[String]) -> Result<Vec<ProbeTarget>, String> {
        let sub = &self.data.subscriptions[self.index(id)?];
        let mut targets = Vec::new();
        for channel_id in channel_ids.iter().take(MAX_PROBE) {
            let Some(channel) = sub.channels.iter().find(|channel| &channel.id == channel_id) else {
                continue;
            };
            targets.push(ProbeTarget {
                id: channel.id.clone(),
                url: channel.url.clone(),
                headers: play_headers(sub, Some(channel)),
                proxy: sub.proxy.clone(),
            });
        }
        Ok(targets)
    }

    fn play(&self, id: &str, channel_id: &str) -> Result<PlayPlan, String> {
        let sub = &self.data.subscriptions[self.index(id)?];
        let channel = sub
            .channels
            .iter()
            .find(|channel| channel.id == channel_id)
            .ok_or_else(|| "频道不存在".to_string())?;
        Ok(PlayPlan {
            url: channel.url.clone(),
            headers: play_headers(sub, Some(channel)),
            proxy: sub.proxy.clone(),
            title: channel.name.clone(),
            live: true,
        })
    }
}

// —— 返回给界面的视图 ——

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionSummary {
    pub id: String,
    pub name: String,
    /// 完整地址只给编辑表单；列表卡片必须用 `urlMasked`。
    pub url: String,
    pub url_masked: String,
    pub epg_url: String,
    pub tvg_url: String,
    pub user_agent: String,
    pub referer: String,
    pub headers: String,
    pub proxy: String,
    pub headers_for_source: bool,
    pub auto_refresh: bool,
    pub refresh_minutes: u32,
    pub hide_preview: bool,
    pub hide_latency: bool,
    pub hide_logo: bool,
    pub hide_groups: bool,
    pub channel_count: usize,
    pub group_count: usize,
    pub favorite_count: usize,
    pub last_refresh_ms: i64,
    pub last_status: String,
    pub last_error: String,
    pub active: bool,
}

impl SubscriptionSummary {
    fn from(sub: &Subscription, active: bool) -> Self {
        Self {
            id: sub.id.clone(),
            name: sub.name.clone(),
            url: sub.url.clone(),
            url_masked: mask_url(&sub.url),
            epg_url: sub.epg_url.clone(),
            tvg_url: sub.tvg_url.clone(),
            user_agent: sub.user_agent.clone(),
            referer: sub.referer.clone(),
            headers: sub.headers.clone(),
            proxy: sub.proxy.clone(),
            headers_for_source: sub.headers_for_source,
            auto_refresh: sub.auto_refresh,
            refresh_minutes: sub.refresh_minutes,
            hide_preview: sub.hide_preview,
            hide_latency: sub.hide_latency,
            hide_logo: sub.hide_logo,
            hide_groups: sub.hide_groups,
            channel_count: sub.channels.len(),
            group_count: sub.groups.len(),
            favorite_count: sub.favorites.len(),
            last_refresh_ms: sub.last_refresh_ms,
            last_status: sub.last_status.clone(),
            last_error: sub.last_error.clone(),
            active,
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ListView {
    active_id: String,
    global_epg_url: String,
    subscriptions: Vec<SubscriptionSummary>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct GroupInfo {
    name: String,
    count: usize,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ChannelView {
    id: String,
    name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    tvg_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    tvg_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    logo: Option<String>,
    groups: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    number: Option<String>,
    url_masked: String,
    favorite: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ChannelsView {
    groups: Vec<GroupInfo>,
    channels: Vec<ChannelView>,
    total: usize,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ProgrammeView {
    title: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    description: Option<String>,
    start_ms: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    end_ms: Option<i64>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct EpgView {
    source: String,
    channels: BTreeMap<String, Vec<ProgrammeView>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PlayPlan {
    url: String,
    headers: Vec<HttpHeader>,
    proxy: String,
    title: String,
    live: bool,
}

// —— 请求 ——

fn validate_http(value: &str, label: &str) -> Result<(), String> {
    let url = Url::parse(value).map_err(|_| format!("{label}无效"))?;
    if !matches!(url.scheme(), "http" | "https") || url.host().is_none() {
        return Err(format!("{label}必须是 HTTP(S) 地址"));
    }
    Ok(())
}

fn new_id() -> String {
    let mut bytes = [0u8; 6];
    if getrandom::fill(&mut bytes).is_err() {
        let stamp = now_ms();
        return format!("iptv-{stamp:x}");
    }
    let random: String = bytes.iter().map(|byte| format!("{byte:02x}")).collect();
    format!("iptv-{random}")
}

fn sanitize_value(value: &str) -> String {
    value
        .trim()
        .chars()
        .filter(|ch| !ch.is_control())
        .take(1024)
        .collect()
}

/// Header 输入框：每行 `Name=Value`，去掉空行与注释，统一 CRLF 为 LF。
fn normalize_header_text(value: &str) -> String {
    value
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .take(64)
        .collect::<Vec<_>>()
        .join("\n")
}

fn custom_headers(value: &str) -> Vec<HttpHeader> {
    value
        .lines()
        .filter_map(|line| {
            let (name, value) = line.split_once('=')?;
            let name = name.trim();
            let value = value.trim();
            if name.is_empty()
                || value.len() > 4096
                || value.chars().any(|ch| ch.is_control())
                || !name.bytes().all(|byte| {
                    byte.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&byte)
                })
            {
                return None;
            }
            Some(HttpHeader { name: name.to_owned(), value: value.to_owned() })
        })
        .take(32)
        .collect()
}

fn set_header(headers: &mut Vec<HttpHeader>, header: HttpHeader) {
    if let Some(existing) = headers
        .iter_mut()
        .find(|known| known.name.eq_ignore_ascii_case(&header.name))
    {
        *existing = header;
    } else if headers.len() < 64 {
        headers.push(header);
    }
}

/// 播放 / EPG / 测速使用的请求头：自定义 Header + UA + Referer + 频道级覆盖。
fn play_headers(sub: &Subscription, channel: Option<&Channel>) -> Vec<HttpHeader> {
    let mut headers = custom_headers(&sub.headers);
    if !sub.user_agent.trim().is_empty() {
        set_header(&mut headers, HttpHeader { name: "User-Agent".into(), value: sub.user_agent.trim().into() });
    }
    if !sub.referer.trim().is_empty() {
        set_header(&mut headers, HttpHeader { name: "Referer".into(), value: sub.referer.trim().into() });
    }
    if let Some(channel) = channel {
        for header in &channel.headers {
            set_header(&mut headers, header.clone());
        }
    }
    headers
}

/// 拉订阅本身：只有「将请求头用于添加配置」打开时才带这些头。
fn fetch_headers(sub: &Subscription) -> Vec<HttpHeader> {
    if sub.headers_for_source {
        play_headers(sub, None)
    } else {
        Vec::new()
    }
}

fn epg_source(sub: &Subscription, global: &str) -> Option<String> {
    for candidate in [&sub.epg_url, &sub.tvg_url, global] {
        if !candidate.trim().is_empty() {
            return Some(candidate.trim().to_owned());
        }
    }
    None
}

fn resolve_epg_url(sub: &Subscription, global: &str) -> Option<String> {
    epg_source(sub, global)
}

fn mask_url(raw: &str) -> String {
    let Ok(url) = Url::parse(raw.trim()) else {
        return "（无效地址）".to_owned();
    };
    let mut out = format!("{}://", url.scheme());
    if !url.username().is_empty() {
        out.push_str("…@");
    }
    out.push_str(url.host_str().unwrap_or(""));
    if let Some(port) = url.port() {
        out.push_str(&format!(":{port}"));
    }
    let path = url.path();
    if !path.is_empty() && path != "/" {
        out.push_str("/…");
    }
    if url.query().is_some() || url.fragment().is_some() {
        out.push_str("?…");
    }
    out
}

/// 网络错误只保留类别，绝不拼接 URL（reqwest 的 Display 会带地址）。
fn net_error(error: reqwest::Error) -> String {
    if error.is_timeout() {
        "请求超时".to_owned()
    } else if error.is_connect() {
        "无法连接服务器".to_owned()
    } else if error.is_redirect() {
        "重定向过多".to_owned()
    } else if error.is_body() || error.is_decode() {
        "响应内容无效".to_owned()
    } else {
        "网络请求失败".to_owned()
    }
}

fn sanitize_error(value: &str) -> String {
    value
        .replace("\r", " ")
        .replace('\n', " ")
        .chars()
        .take(200)
        .collect()
}

fn build_client(proxy: &str, timeout: Duration) -> Result<reqwest::blocking::Client, String> {
    let mut builder = reqwest::blocking::Client::builder()
        .timeout(timeout)
        .connect_timeout(Duration::from_secs(8))
        .redirect(reqwest::redirect::Policy::limited(5))
        .user_agent(format!("DVPlayer/{}", env!("CARGO_PKG_VERSION")));
    if !proxy.trim().is_empty() {
        let proxy = sources::normalize_proxy(proxy).ok_or_else(|| "代理地址无效".to_string())?;
        builder = builder
            .proxy(reqwest::Proxy::all(&proxy).map_err(|_| "代理地址无效".to_string())?);
    }
    builder.build().map_err(|_| "无法初始化网络客户端".to_string())
}

fn http_get(
    url: &str,
    headers: &[HttpHeader],
    proxy: &str,
    limit: usize,
    timeout: Duration,
) -> Result<Vec<u8>, String> {
    let client = build_client(proxy, timeout)?;
    let mut request = client.get(url);
    for header in headers {
        request = request.header(&header.name, &header.value);
    }
    let response = request.send().map_err(net_error)?;
    let status = response.status();
    if !status.is_success() {
        return Err(format!("服务器返回 HTTP {}", status.as_u16()));
    }
    if let Some(length) = response.content_length() {
        if length > limit as u64 {
            return Err("订阅内容过大".into());
        }
    }
    let mut body = Vec::new();
    response
        .take(limit as u64 + 1)
        .read_to_end(&mut body)
        .map_err(|_| "读取响应失败".to_string())?;
    if body.len() > limit {
        return Err("订阅内容过大".into());
    }
    Ok(body)
}

fn probe_one(url: &str, headers: &[HttpHeader], proxy: &str) -> Option<u64> {
    let client = build_client(proxy, Duration::from_secs(3)).ok()?;
    let started = Instant::now();
    let mut request = client.head(url);
    for header in headers {
        request = request.header(&header.name, &header.value);
    }
    match request.send() {
        Ok(response) if response.status().is_success() => Some(started.elapsed().as_millis() as u64),
        Ok(_) => {
            let started = Instant::now();
            let mut request = client.get(url).header("Range", "bytes=0-0");
            for header in headers {
                request = request.header(&header.name, &header.value);
            }
            request
                .send()
                .ok()
                .filter(|response| response.status().is_success() || response.status().as_u16() == 206)
                .map(|_| started.elapsed().as_millis() as u64)
        }
        Err(_) => None,
    }
}

fn apply_playlist(sub: &mut Subscription, parsed: ParsedPlaylist) {
    sub.tvg_url = parsed.tvg_urls.first().cloned().unwrap_or_default();
    sub.channels = parsed.channels;
    // 分组去重用哈希表：频道多、分组多时逐条线性比对是 O(n²)。
    let mut known: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut groups: Vec<String> = Vec::new();
    for channel in &sub.channels {
        for label in &channel.groups {
            if known.insert(label.clone()) {
                groups.push(label.clone());
            }
        }
    }
    sub.groups = groups;
    // 收藏按频道 id 过滤；频道表可能几万条，先建 id 集合再查，别逐条线性扫。
    let live: std::collections::HashSet<&str> =
        sub.channels.iter().map(|channel| channel.id.as_str()).collect();
    sub.favorites.retain(|favorite| live.contains(favorite.as_str()));
}

/// 拉一个订阅的播放列表并在锁外解析（refresh_prepare 的配套）。
fn fetch_playlist(config: &Subscription) -> Result<ParsedPlaylist, String> {
    let headers = fetch_headers(config);
    let body =
        http_get(&config.url, &headers, &config.proxy, parse::MAX_PLAYLIST_BYTES, Duration::from_secs(30))?;
    let base = Url::parse(&config.url).ok();
    parse::parse(&body, base.as_ref())
}

/// 一条待测速的频道（probe_targets 在锁内复制出来，探测在锁外跑）。
struct ProbeTarget {
    id: String,
    url: String,
    headers: Vec<HttpHeader>,
    proxy: String,
}

/// 一次节目单请求的中间状态（epg_begin 锁内产出，epg_end 锁内消费）。
struct EpgSession {
    sub: Subscription,
    url: String,
    /// 缓存命中时已带节目单；None = 需要在锁外抓取。
    guide: Option<epg::Guide>,
    channel_ids: Vec<String>,
}

/// 锁外抓 XMLTV / DIYP 并解析（epg_begin 的配套）。
fn fetch_epg(session: &EpgSession, utc_offset_minutes: i32) -> Result<epg::Guide, String> {
    let headers = play_headers(&session.sub, None);
    let body = http_get(
        &session.url,
        &headers,
        &session.sub.proxy,
        MAX_EPG_BYTES,
        Duration::from_secs(25),
    )?;
    epg::parse(&body, utc_offset_minutes)
}

/// 并发 TCP 建连测速（锁外执行）。
fn probe_all(targets: &[ProbeTarget]) -> BTreeMap<String, u64> {
    let mut result = BTreeMap::new();
    let workers = 6usize;
    let chunk_size = (targets.len().max(1) + workers - 1) / workers;
    let chunks: Vec<&[ProbeTarget]> = targets.chunks(chunk_size).collect();
    let collected = Mutex::new(Vec::new());
    std::thread::scope(|scope| {
        for chunk in chunks {
            let collected = &collected;
            scope.spawn(move || {
                let mut local = Vec::new();
                for target in chunk {
                    if let Some(ms) = probe_one(&target.url, &target.headers, &target.proxy) {
                        local.push((target.id.clone(), ms));
                    }
                }
                if let Ok(mut sink) = collected.lock() {
                    sink.extend(local);
                }
            });
        }
    });
    if let Ok(items) = collected.into_inner() {
        for (id, ms) in items {
            result.insert(id, ms);
        }
    }
    result
}

// —— 全局 store 与 JSON 分发 ——

static STORE: Mutex<Option<Store>> = Mutex::new(None);

/// 取 store 锁。panic 会让 std 锁「中毒」，之后每次 lock 都报错——不恢复
/// 的话，任何一个操作里的 panic 都会让直播功能永久报「直播状态不可用」。
/// Store 的每次操作都是「改完立刻落盘」，中毒时内存里的状态仍然一致，
/// 恢复继续用是安全的。
fn lock_store() -> std::sync::MutexGuard<'static, Option<Store>> {
    STORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn with_store<T>(f: impl FnOnce(&mut Store) -> Result<T, String>) -> Result<T, String> {
    let mut guard = lock_store();
    let store = guard.as_mut().ok_or_else(|| "直播数据目录未初始化".to_string())?;
    f(store)
}

/// 正在刷新的订阅 id（跨调用）。refreshDue 可能被多处反复触发（打开页面 /
/// 定时到期 / 手动刷新撞在一起），每个订阅又是串行刷、单个最长 30s：同一
/// 订阅已有刷新在途时再刷一遍只会叠加重复请求。认领制：第一个调用者做网络
/// I/O，后来的直接跳过。锁里只有集合读写，绝不跨网络 I/O（与 STORE 锁同一
/// 纪律）。
static REFRESHING: std::sync::LazyLock<Mutex<HashSet<String>>> =
    std::sync::LazyLock::new(|| Mutex::new(HashSet::new()));

fn lock_refreshing() -> std::sync::MutexGuard<'static, HashSet<String>> {
    // 与 lock_store 同样的中毒容忍：认领表里残留脏 id 会让该订阅永远跳过刷新，
    // 恢复继续用比永久卡住安全。
    REFRESHING.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// 认领一次订阅刷新的 RAII 守卫：认领失败说明该 id 已有刷新在途，调用方应
/// 跳过；drop 时（含 panic 展开）释放认领。
struct RefreshGuard(String);

impl RefreshGuard {
    /// 认领成功返回守卫；该 id 已有刷新在途时返回 None。
    fn claim(id: &str) -> Option<Self> {
        let mut set = lock_refreshing();
        if !set.insert(id.to_owned()) {
            return None;
        }
        Some(Self(id.to_owned()))
    }
}

impl Drop for RefreshGuard {
    fn drop(&mut self) {
        lock_refreshing().remove(&self.0);
    }
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct DirPayload {
    dir: String,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct IdPayload {
    id: String,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct SavePayload {
    subscription: Subscription,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct ChannelsPayload {
    id: String,
    group: String,
    query: String,
    favorites_only: bool,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct FavoritePayload {
    id: String,
    channel_id: String,
    favorite: bool,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct EpgPayload {
    id: String,
    channel_ids: Vec<String>,
    utc_offset_minutes: i32,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct PlayPayload {
    id: String,
    channel_id: String,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct EprobePayload {
    id: String,
    channel_ids: Vec<String>,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct GlobalEpgPayload {
    url: String,
}

fn decode<T: for<'de> Deserialize<'de> + Default>(payload: &str) -> Result<T, String> {
    if payload.trim().is_empty() {
        return Ok(T::default());
    }
    serde_json::from_str(payload).map_err(|_| "参数格式不正确".to_string())
}

/// 单一入口：`op` 是操作名，`payload` 是 JSON。返回 `serde_json::Value`。
pub fn call(op: &str, payload: &str) -> Result<Value, String> {
    match op {
        "setDir" => {
            let input: DirPayload = decode(payload)?;
            if input.dir.trim().is_empty() {
                return Err("数据目录为空".into());
            }
            let dir = PathBuf::from(input.dir.trim());
            let mut guard = lock_store();
            if guard.as_ref().is_none_or(|store| store.dir != dir) {
                *guard = Some(Store::open(&dir)?);
            }
            Ok(json!(true))
        }
        "list" => with_store(|store| Ok(json!(store.list()))),
        "save" => {
            let input: SavePayload = decode(payload)?;
            with_store(|store| Ok(json!(store.save(input.subscription)?)))
        }
        "remove" => {
            let input: IdPayload = decode(payload)?;
            with_store(|store| Ok(json!(store.remove(&input.id)?)))
        }
        "activate" => {
            let input: IdPayload = decode(payload)?;
            with_store(|store| Ok(json!(store.activate(&input.id)?)))
        }
        "refresh" => {
            let input: IdPayload = decode(payload)?;
            // 同一订阅已有刷新在途（手动连点 / 与 refreshDue 撞上）：直接回当前
            // 摘要，不再叠一次最长 30s 的网络往返；在途那次刷完状态自然会更新。
            let Some(_guard) = RefreshGuard::claim(&input.id) else {
                return with_store(|store| Ok(json!(store.summary(&input.id)?)));
            };
            let config = with_store(|store| store.refresh_prepare(&input.id))?;
            let outcome = fetch_playlist(&config);
            let summary = with_store(|store| store.refresh_finish(&config, outcome))?;
            Ok(json!(summary))
        }
        "refreshDue" => {
            let ids = with_store(|store| Ok(store.due_ids()))?;
            for id in ids {
                // 已有刷新在途的订阅直接跳过，避免重复刷新叠加；守卫在每轮
                // 迭代结束（或 panic 展开）时释放认领。
                let Some(_guard) = RefreshGuard::claim(&id) else {
                    continue;
                };
                // 单个订阅失败不影响其它订阅；结果状态在 summaries 里。
                if let Ok(config) = with_store(|store| store.refresh_prepare(&id)) {
                    let outcome = fetch_playlist(&config);
                    let _ = with_store(|store| store.refresh_finish(&config, outcome));
                }
            }
            with_store(|store| Ok(json!(store.summaries())))
        }
        "channels" => {
            let input: ChannelsPayload = decode(payload)?;
            with_store(|store| Ok(json!(store.channels(&input.id, &input.group, &input.query, input.favorites_only)?)))
        }
        "favorite" => {
            let input: FavoritePayload = decode(payload)?;
            with_store(|store| Ok(json!(store.favorite(&input.id, &input.channel_id, input.favorite)?)))
        }
        "epg" => {
            let input: EpgPayload = decode(payload)?;
            let session = with_store(|store| store.epg_begin(&input))?;
            // 缓存命中（url 为空或已带 guide）就不发请求。
            let fetched = if session.url.is_empty() || session.guide.is_some() {
                Ok(epg::Guide::default())
            } else {
                fetch_epg(&session, input.utc_offset_minutes)
            };
            with_store(|store| Ok(json!(store.epg_end(session, fetched))))
        }
        "probe" => {
            let input: EprobePayload = decode(payload)?;
            let targets = with_store(|store| store.probe_targets(&input.id, &input.channel_ids))?;
            Ok(json!(probe_all(&targets)))
        }
        "play" => {
            let input: PlayPayload = decode(payload)?;
            with_store(|store| Ok(json!(store.play(&input.id, &input.channel_id)?)))
        }
        "setGlobalEpg" => {
            let input: GlobalEpgPayload = decode(payload)?;
            with_store(|store| Ok(json!(store.set_global_epg(&input.url)?)))
        }
        _ => Err("不支持的直播操作".into()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use crate::iptv::parse::UNGROUPED;
    use std::net::TcpListener;

    fn store() -> (tempfile::TempDir, Store) {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(dir.path()).unwrap();
        (dir, store)
    }

    fn subscription(url: &str) -> Subscription {
        Subscription {
            name: "电视直播".into(),
            url: url.into(),
            ..Subscription::default()
        }
    }

    #[cfg(unix)]
    #[test]
    fn store_file_is_private_to_the_user() {
        use std::os::unix::fs::PermissionsExt;
        let (dir, mut store) = store();
        let path = dir.path().join(STORE_FILE);
        std::fs::write(&path, b"{}").unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o644)).unwrap();
        store.save(subscription("https://example.invalid/a.m3u")).unwrap();
        let mode = std::fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
    }

    #[test]
    fn save_list_activate_and_remove() {
        let (_dir, mut store) = store();
        let first = store.save(subscription("https://example.invalid/a.m3u")).unwrap();
        assert!(first.active);
        assert_eq!(first.name, "电视直播");
        let second = store.save(subscription("https://example.invalid/b.m3u")).unwrap();
        assert!(!second.active);
        assert_eq!(store.list().subscriptions.len(), 2);
        store.activate(&second.id).unwrap();
        assert_eq!(store.list().active_id, second.id);
        store.remove(&first.id).unwrap();
        assert_eq!(store.list().subscriptions.len(), 1);
    }

    #[test]
    fn save_rejects_bad_urls_and_defaults_name() {
        let (_dir, mut store) = store();
        assert!(store.save(subscription("file:///etc/passwd")).is_err());
        let mut unnamed = subscription("https://example.invalid/a.m3u");
        unnamed.name = "   ".into();
        let summary = store.save(unnamed).unwrap();
        assert_eq!(summary.name, DEFAULT_NAME);
    }

    #[test]
    fn url_change_clears_cache_but_settings_keeps_it() {
        let (_dir, mut store) = store();
        let saved = store.save(subscription("https://example.invalid/a.m3u")).unwrap();
        let index = store.index(&saved.id).unwrap();
        store.data.subscriptions[index].channels.push(Channel {
            id: "c1".into(),
            name: "CCTV-1".into(),
            url: "https://example.invalid/1".into(),
            groups: vec!["央视".into()],
            ..Channel::default()
        });
        store.data.subscriptions[index].favorites.push("c1".into());
        let mut edit = store.data.subscriptions[index].clone();
        edit.name = "改名".into();
        let kept = store.save(edit).unwrap();
        assert_eq!(kept.channel_count, 1);
        let mut edit = store.data.subscriptions[index].clone();
        edit.url = "https://example.invalid/b.m3u".into();
        let cleared = store.save(edit).unwrap();
        assert_eq!(cleared.channel_count, 0);
        assert_eq!(cleared.last_status, "never");
    }

    #[test]
    fn custom_headers_and_play_plan_merge() {
        let (_dir, mut store) = store();
        let mut input = subscription("https://example.invalid/a.m3u");
        input.user_agent = "qq live".into();
        input.referer = "https://example.invalid/".into();
        input.headers = "X-Test=1\nBad line\n# comment\nX-Test=2".into();
        input.headers_for_source = false;
        let saved = store.save(input).unwrap();
        let index = store.index(&saved.id).unwrap();
        let sub = &store.data.subscriptions[index];
        assert!(fetch_headers(sub).is_empty());
        let headers = play_headers(sub, None);
        assert!(headers.iter().any(|header| header.name == "User-Agent" && header.value == "qq live"));
        assert!(headers.iter().any(|header| header.name == "Referer"));
        assert!(headers.iter().any(|header| header.name == "X-Test" && header.value == "2"));
        assert!(!headers.iter().any(|header| header.name == "Bad line"));
    }

    #[test]
    fn epg_priority_is_subscription_then_playlist_then_global() {
        let mut sub = subscription("https://example.invalid/a.m3u");
        sub.tvg_url = "https://example.invalid/tvg.xml".into();
        assert_eq!(epg_source(&sub, "https://example.invalid/global.xml").as_deref(), Some("https://example.invalid/tvg.xml"));
        sub.epg_url = "https://example.invalid/sub.xml".into();
        assert_eq!(epg_source(&sub, "https://example.invalid/global.xml").as_deref(), Some("https://example.invalid/sub.xml"));
        sub.epg_url.clear();
        sub.tvg_url.clear();
        assert_eq!(epg_source(&sub, "https://example.invalid/global.xml").as_deref(), Some("https://example.invalid/global.xml"));
        assert_eq!(epg_source(&sub, ""), None);
    }

    #[test]
    fn masked_urls_hide_query_and_path() {
        let masked = mask_url("https://live.example.invalid:8443/ptv/live.m3u?userid=123&sign=secret");
        assert_eq!(masked, "https://live.example.invalid:8443/…?…");
        assert!(!masked.contains("123"));
        assert!(!masked.contains("secret"));
        assert_eq!(mask_url("not a url"), "（无效地址）");
    }

    #[test]
    fn channels_filter_group_query_and_favorites() {
        let (_dir, mut store) = store();
        let saved = store.save(subscription("https://example.invalid/a.m3u")).unwrap();
        let index = store.index(&saved.id).unwrap();
        store.data.subscriptions[index].channels = vec![
            Channel { id: "a".into(), name: "CCTV-1".into(), url: "https://example.invalid/1".into(), groups: vec!["央视".into()], ..Channel::default() },
            Channel { id: "b".into(), name: "湖南卫视".into(), url: "https://example.invalid/2".into(), groups: vec!["地方".into()], ..Channel::default() },
        ];
        store.data.subscriptions[index].groups = vec!["央视".into(), "地方".into()];
        store.favorite(&saved.id, "b", true).unwrap();
        let all = store.channels(&saved.id, "", "", false).unwrap();
        assert_eq!(all.total, 2);
        assert_eq!(all.groups.len(), 2);
        let group = store.channels(&saved.id, "地方", "", false).unwrap();
        assert_eq!(group.total, 1);
        let query = store.channels(&saved.id, "", "cctv", false).unwrap();
        assert_eq!(query.total, 1);
        let favorites = store.channels(&saved.id, "", "", true).unwrap();
        assert_eq!(favorites.channels[0].id, "b");
        assert!(favorites.channels[0].favorite);
    }

    #[test]
    fn refresh_parses_http_playlist() {
        let body = "#EXTM3U\n#EXTINF:-1 group-title=\"央视\",CCTV-1\nhttp://127.0.0.1/live.m3u8\n";
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let payload = body.to_owned();
        std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = [0u8; 2048];
            let _ = stream.read(&mut request);
            let response = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                payload.len(),
                payload
            );
            let _ = stream.write_all(response.as_bytes());
        });
        let (_dir, mut store) = store();
        let saved = store.save(subscription(&format!("http://{address}/list.m3u"))).unwrap();
        let config = store.refresh_prepare(&saved.id).unwrap();
        let refreshed = store.refresh_finish(&config, fetch_playlist(&config)).unwrap();
        assert_eq!(refreshed.channel_count, 1);
        assert_eq!(refreshed.group_count, 1);
        assert_eq!(refreshed.last_status, "ready");
        assert_eq!(store.data.subscriptions[0].channels[0].name, "CCTV-1");
    }

    #[test]
    fn refresh_due_only_touches_due_subscriptions() {
        let (_dir, mut store) = store();
        let due = store.save(Subscription {
            name: "到期".into(),
            url: "http://127.0.0.1:1/list.m3u".into(),
            auto_refresh: true,
            refresh_minutes: 15,
            ..Subscription::default()
        }).unwrap();
        let recent = store.save(Subscription {
            name: "刚刷过".into(),
            url: "https://example.invalid/recent.m3u".into(),
            auto_refresh: true,
            refresh_minutes: 15,
            ..Subscription::default()
        }).unwrap();
        let manual = store.save(Subscription {
            name: "手动".into(),
            url: "https://example.invalid/manual.m3u".into(),
            auto_refresh: false,
            ..Subscription::default()
        }).unwrap();
        let now = now_ms();
        let recent_index = store.index(&recent.id).unwrap();
        store.data.subscriptions[recent_index].last_refresh_ms = now;
        let ids = store.due_ids();
        assert_eq!(ids, vec![due.id.clone()]);
        for id in ids {
            let config = store.refresh_prepare(&id).unwrap();
            let _ = store.refresh_finish(&config, fetch_playlist(&config));
        }
        let summaries = store.summaries();
        let find = |id: &str| summaries.iter().find(|item| item.id == id).unwrap();
        assert_eq!(find(&due.id).last_status, "error");
        assert_eq!(find(&recent.id).last_status, "never");
        assert_eq!(find(&manual.id).last_status, "never");
    }

    /// I 回归：刷新跨调用去重（refreshDue / 手动 refresh 都走 REFRESHING 认领
    /// 集合）：同一订阅已有刷新在途时，后来的调用直接跳过，不再叠一次网络
    /// 往返。全局 STORE 不允许两个测试同时 setDir，两个场景合成一个测试。
    #[test]
    fn refreshes_are_deduplicated_across_calls() {
        use std::sync::atomic::Ordering;
        use std::sync::mpsc;

        let dir = tempfile::tempdir().unwrap();
        call("setDir", &json!({ "dir": dir.path().to_str().unwrap() }).to_string()).unwrap();
        let saved: Value = call(
            "save",
            &json!({
                "subscription": {
                    "name": "手动",
                    "url": "https://example.invalid/a.m3u",
                    "autoRefresh": false
                }
            }).to_string(),
        ).unwrap();
        let id = saved["id"].as_str().unwrap().to_owned();

        // —— 手动 refresh：认领未释放时直接回当前摘要，不再发请求 ——
        let guard = RefreshGuard::claim(&id).unwrap();
        let started = Instant::now();
        let reply = call("refresh", &json!({ "id": id }).to_string()).unwrap();
        assert!(started.elapsed() < Duration::from_secs(2), "在途期间应跳过而不是再刷一遍");
        assert_eq!(reply["lastStatus"], json!("never"), "跳过时应回当前摘要");
        drop(guard);

        // —— refreshDue：同一订阅在途时第二个调用秒回、只发一次请求 ——
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (entered_tx, entered_rx) = mpsc::channel::<()>();
        let (release_tx, release_rx) = mpsc::channel::<()>();
        let requests = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counter = std::sync::Arc::clone(&requests);
        std::thread::spawn(move || {
            // 一轮 refreshDue 只会发一个订阅列表请求，接一次就够。
            let Ok((mut stream, _)) = listener.accept() else { return };
            counter.fetch_add(1, Ordering::SeqCst);
            let _ = entered_tx.send(());
            // 挂到测试放行才回包：稳定制造「第一个 refreshDue 还在途」的窗口。
            let _ = release_rx.recv();
            let mut request = [0u8; 2048];
            let _ = stream.read(&mut request);
            let body = "#EXTM3U\n";
            let response = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = stream.write_all(response.as_bytes());
        });
        let slow = call(
            "save",
            &json!({
                "subscription": {
                    "name": "在途",
                    "url": format!("http://{address}/list.m3u"),
                    "autoRefresh": true,
                    "refreshMinutes": 15
                }
            }).to_string(),
        ).unwrap();
        let slow_id = slow["id"].as_str().unwrap().to_owned();

        let first = std::thread::spawn(|| call("refreshDue", "{}"));
        entered_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("第一个 refreshDue 应已进入网络 I/O");
        let started = Instant::now();
        let second = call("refreshDue", "{}").unwrap();
        assert!(started.elapsed() < Duration::from_secs(2), "在途期间应跳过而不是再刷一遍");
        assert_eq!(requests.load(Ordering::SeqCst), 1, "只应发一次请求");
        assert!(
            second.as_array().unwrap().iter().any(|item| item["id"] == json!(slow_id)),
            "跳过也应回完整的 summaries"
        );

        release_tx.send(()).unwrap();
        first.join().unwrap().unwrap();
        assert!(lock_refreshing().is_empty(), "刷完后认领应全部释放");
    }

    #[test]
    fn refresh_failure_keeps_old_channels_and_strips_url() {
        let (_dir, mut store) = store();
        let saved = store.save(subscription("http://127.0.0.1:1/list.m3u")).unwrap();
        let index = store.index(&saved.id).unwrap();
        store.data.subscriptions[index].channels.push(Channel {
            id: "c1".into(),
            name: "Old".into(),
            url: "https://example.invalid/1".into(),
            groups: vec![UNGROUPED.into()],
            ..Channel::default()
        });
        let config = store.refresh_prepare(&saved.id).unwrap();
        let error = store.refresh_finish(&config, fetch_playlist(&config)).unwrap_err();
        assert!(!error.contains("127.0.0.1:1"));
        assert_eq!(store.data.subscriptions[index].channels.len(), 1);
        assert_eq!(store.data.subscriptions[index].last_status, "error");
    }

    #[test]
    fn epg_cache_and_lookup_follow_channel_tags() {
        let (_dir, mut store) = store();
        let saved = store.save(subscription("https://example.invalid/a.m3u")).unwrap();
        let index = store.index(&saved.id).unwrap();
        store.data.subscriptions[index].channels = vec![Channel {
            id: "c1".into(),
            name: "CCTV-1 综合".into(),
            tvg_id: Some("cctv1".into()),
            tvg_name: Some("CCTV-1".into()),
            url: "https://example.invalid/1".into(),
            groups: vec!["央视".into()],
            ..Channel::default()
        }];
        let now = now_ms();
        let mut guide = epg::Guide::default();
        guide.by_id.insert("cctv1".into(), vec![epg::Programme {
            title: "新闻联播".into(),
            description: None,
            start_ms: now + 60_000,
            end_ms: Some(now + 3_600_000),
        }]);
        store.data.subscriptions[index].epg_cache = EpgCache {
            url: "https://example.invalid/epg.xml".into(),
            fetched_ms: now,
            guide,
        };
        store.data.subscriptions[index].epg_url = "https://example.invalid/epg.xml".into();
        let payload = EpgPayload { id: saved.id, channel_ids: vec!["c1".into()], utc_offset_minutes: 480 };
        let session = store.epg_begin(&payload).unwrap();
        // 缓存命中：不发请求，第二段直接拼视图。
        let view = store.epg_end(session, Ok(epg::Guide::default()));
        assert_eq!(view.channels["c1"][0].title, "新闻联播");
        assert!(view.source.contains("example.invalid"));
        assert!(!view.source.contains("epg.xml"));
    }

    #[test]
    fn corrupt_store_file_is_backed_up_and_rebuilt() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(STORE_FILE);
        // 模拟断电写一半的 JSON。
        std::fs::write(&path, b"{\"subscriptions\": [truncated").unwrap();
        let store = Store::open(dir.path()).unwrap();
        assert!(store.data.subscriptions.is_empty());
        // 原文件被备份（.corrupt-* 后缀），主文件让位给新数据。
        let backups: Vec<_> = std::fs::read_dir(dir.path())
            .unwrap()
            .filter_map(|entry| entry.ok().map(|e| e.file_name().to_string_lossy().into_owned()))
            .filter(|name| name.starts_with(&format!("{STORE_FILE}.corrupt-")))
            .collect();
        assert_eq!(backups.len(), 1);
        // 重建后可以正常保存，且落盘的是全新数据。
        let mut store = store;
        store.save(subscription("https://example.invalid/a.m3u")).unwrap();
        let reopened = Store::open(dir.path()).unwrap();
        assert_eq!(reopened.data.subscriptions.len(), 1);
    }

    #[test]
    fn play_plan_carries_subscription_proxy() {
        let (_dir, mut store) = store();
        let saved = store.save(Subscription {
            name: "代理订阅".into(),
            url: "https://example.invalid/a.m3u".into(),
            proxy: "http://127.0.0.1:7890".into(),
            ..Subscription::default()
        }).unwrap();
        let index = store.index(&saved.id).unwrap();
        store.data.subscriptions[index].channels = vec![Channel {
            id: "c1".into(),
            name: "CCTV-1".into(),
            url: "http://127.0.0.1/live.m3u8".into(),
            groups: vec![UNGROUPED.into()],
            ..Channel::default()
        }];
        // 播放计划必须把订阅代理带出去：直播页起播走的就是它。
        let plan = store.play(&saved.id, "c1").unwrap();
        assert_eq!(plan.proxy, "http://127.0.0.1:7890");
        assert!(plan.live);
    }
}
