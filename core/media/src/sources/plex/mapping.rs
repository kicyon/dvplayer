use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::Value;

use super::error::{provider_error, ApiError};
use crate::sources::MediaSource;
use crate::{HttpHeader, ImageSource, ListQuery, MediaDetail, MediaItem, MediaKind, MediaLibrary,
    Paged, Person, PlayRecord, PlaySource, Result};

use super::routes::Routes;

pub(crate) struct PlexSource {
    pub id: String,
    pub name: String,
    pub principal: String,
    pub routes: Arc<Routes>,
    search_cache: Mutex<Option<SearchCache>>,
}

struct SearchCache {
    fetched: Instant,
    entries: Vec<SearchEntry>,
}

struct SearchEntry {
    item: MediaItem,
    title_norm: String,
    sort_norm: String,
}

impl MediaSource for PlexSource {
    fn kind(&self) -> &'static str { "plex" }
    fn name(&self) -> &str { &self.name }
    fn login(&mut self) -> Result<()> { self.routes.pick(false).map(|_| ()).map_err(ApiError::into_media) }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        let response = self.get("/library/sections", &[])?;
        Ok(rows(container(&response)?, "Directory")?.iter().filter_map(|value| {
            let category = match value["type"].as_str()? { "movie" => "movie", "show" => "tv", _ => return None };
            Some(MediaLibrary { id: identifier(&value["key"])?, title: required(value, "title")?.into(),
                source_id: self.id.clone(), poster_path: text(value, "thumb"), category: category.into() })
        }).collect())
    }

    fn items(&self, library: &str, page: i32, size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        self.page(BrowseTarget::Library(library),page,size,query)
    }

    fn children(&self, id: &str, page: i32, size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        self.page(BrowseTarget::Parent(id),page,size,query)
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        // Plex 的 /hubs/search 只按它自己的索引查 title；用户把拼音首字母写进
        // titleSort（例如 axcw → 爱笑会议室）时查不到。先查本地目录的 title/titleSort，
        // 再合并 provider 结果，保证标题、排序标题和拼音首字母都能模糊匹配。
        let mut items = self.local_search(query).unwrap_or_else(|error| {
            eprintln!("[plex] {}: {}", "plex.search", format!("local catalog unavailable: {:?}", error));
            Vec::new()
        });
        let response = self.get("/hubs/search", &[("query", query.to_owned()), ("limit", "50".into())])?;
        let container = container(&response)?;
        for hub in rows(container, "Hub")? {
            for value in rows(hub, "Metadata")? {
                // 搜索结果只要最外层：Plex 的季 / 集 / 合集不单独出卡。
                // （episode 的 parentRatingKey 是季；先 promote 会变成“第几季”卡片。）
                if !matches!(value["type"].as_str(), Some("movie" | "show" | "video")) {
                    continue;
                }
                if let Some(item) = item(&self.id,value) {
                    if !items.iter().any(|existing| existing.id == item.id) {
                        items.push(item);
                    }
                }
            }
        }
        items.truncate(50);
        Ok(items)
    }

    fn detail(&self, id: &str) -> Result<MediaDetail> {
        let response = self.get(&format!("/library/metadata/{}", path_id(id)?), &[])?;
        let item = detail_item(&response, id)?;
        let kind = kind(item);
        let playable = matches!(kind, MediaKind::Movie | MediaKind::Episode | MediaKind::Video);
        Ok(MediaDetail { id:id.to_owned(), title:required(item, "title").ok_or_else(invalid)?.into(),
            kind, original_title:text(item, "originalTitle"), overview:text(item, "summary"),
            poster_path:text(item, "thumb"), backdrop_path:text(item, "art"), logo_path:None,
            rating:rating(item), release_date:text(item, "originallyAvailableAt"),
            runtime_seconds:number(&item["duration"]).map(|ms| ms / 1000),
            season_count:if kind == MediaKind::Series { positive_int(item, "childCount") } else { None },
            local_season_count:None, episode_count:positive_int(item, "leafCount"), local_episode_count:None,
            status:None, resolution:None, audio_type:None, color_range:None,
            play_item_id:playable.then(|| id.to_owned()), single_child_id:None,
            parent_id:identifier(&item["parentRatingKey"]), is_favorite:None,
            is_watched:number(&item["viewCount"]).map(|count| count > 0),
            tmdb_id:guid(item,"tmdb://"), imdb_id:guid(item,"imdb://") })
    }

    fn people(&self, id: &str) -> Result<Vec<Person>> {
        let response = self.get(&format!("/library/metadata/{}", path_id(id)?), &[])?;
        let item = detail_item(&response,id)?;
        let mut people = Vec::new();
        for (shape, job) in [("Role", "演员"), ("Director", "导演"), ("Writer", "编剧")] {
            people.extend(rows(item, shape)?.iter().filter_map(|person| {
                Some(Person { id:identifier(&person["id"]).unwrap_or_default(),
                    name:required(person,"tag")?.to_owned(), role:text(person,"role"), job:Some(job.into()),
                    image_path:text(person,"thumb").filter(|value| value.starts_with('/')) })
            }));
        }
        Ok(people)
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        let response = self.get("/hubs/continueWatching/items", &[("X-Plex-Container-Size", "50".into())])?;
        Ok(rows(container(&response)?, "Metadata")?.iter().filter_map(|item| {
            let item_id = identifier(&item["ratingKey"])?;
            Some(PlayRecord { item_id, title:required(item,"title")?.into(), source_id:self.id.clone(),
                series_title:text(item,"grandparentTitle"), parent_id:identifier(&item["parentRatingKey"]),
                series_id:identifier(&item["grandparentRatingKey"]), season_number:positive_int(item,"parentIndex"),
                episode_number:positive_int(item,"index"), poster_path:text(item,"thumb"),
                position_seconds:number(&item["viewOffset"]).unwrap_or(0) / 1000,
                duration_seconds:number(&item["duration"]).unwrap_or(0) / 1000,
                last_played:item["lastViewedAt"].as_i64() })
        }).collect())
    }

    fn report_progress(&self, _: &str, _: i64, _: i64) -> Result<()> {
        // Plex progress is only accepted through a version-scoped v2 playback session.
        Err(ApiError::new("UNSUPPORTED_CAPABILITY", "Plex progress requires an active Plex playback session").into_media())
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        let played = super::playback::resolve(&self.routes, item_id).map_err(ApiError::into_media)?;
        let duration = played.duration_ms.unwrap_or(0) / 1000;
        let position = played.start_ms.unwrap_or(0) / 1000;
        Ok(PlaySource {
            item_id: item_id.to_string(),
            title: self.name.clone(),
            url: played.url,
            headers: vec![HttpHeader { name: "X-Plex-Token".into(), value: played.token }],
            is_direct: true,
            disc: false,
            media_guid: item_id.to_string(),
            video_guid: None,
            audio_guid: None,
            subtitle_guid: None,
            position_seconds: position,
            duration_seconds: duration,
            overview: None,
            poster_path: None,
            resolution: None,
            color_range: None,
            dolby_vision: false,
            video_codec: played.container,
            audio_codec: None,
            audio_streams: Vec::new(),
            subtitle_streams: Vec::new(),
            proxy: String::new(),
        })
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        if !path.starts_with("/library/") && !path.starts_with("/photo/") {
            return Err(ApiError::invalid("image_path").into_media());
        }
        let route = self.routes.pick(false).map_err(ApiError::into_media)?;
        let (url, token) = self.routes.plan_url(&route, path).map_err(ApiError::into_media)?;
        Ok(ImageSource { url, headers:vec![HttpHeader { name:"X-Plex-Token".into(), value:token.to_str().map_err(|_| invalid())?.into() }], proxy:String::new() })
    }
}

/// 按 [`SourceConfig`] 造一个 Plex 适配器。
///
/// 配置约定（与飞牛 / Emby 对齐，界面不用为 Plex 单开一套字段）：
/// - `base`：服务器地址（用户在「添加服务器」里填的，账号令牌由 Plex 登录写回）
/// - `password`：X-Plex-Token（登录成功后由界面存回来；API Key 模式也用它）
/// - `username`：Plex 账号的 principal（用于区分同服务器上的不同成员）
///
/// 没填地址就返回 None，交给上层报「未配置」，和别的源一致。
pub(crate) fn create(config: &crate::sources::SourceConfig) -> PlexSource {
    let token = config.password.trim();
    let candidates = if config.base.trim().is_empty() {
        Vec::new()
    } else {
        super::discovery::Candidate::manual(config.id.as_str(), config.base.trim())
            .map(|route| vec![route])
            .unwrap_or_default()
    };
    let https_required = candidates.first().is_some_and(|route| route.secure());
    let routes = super::routes::Routes::new(
        config.id.clone(),
        config.id.clone(),
        token,
        candidates,
        https_required,
    );
    match routes {
        Ok(routes) => PlexSource::new(
            config.id.clone(),
            config.name.clone(),
            config.username.clone(),
            std::sync::Arc::new(routes),
        ),
        // token 非法（空 / 超长 / 含控制字符）：留着空 routes，登录时报 NEEDS_AUTH，
        // 比在构造期 panic 好——界面还能显示这张卡片并让用户重新登录。
        Err(_) => PlexSource::new(
            config.id.clone(),
            config.name.clone(),
            config.username.clone(),
            std::sync::Arc::new(
                super::routes::Routes::new(
                    config.id.clone(),
                    config.id.clone(),
                    "invalid",
                    Vec::new(),
                    false,
                )
                .expect("empty candidate list never fails"),
            ),
        ),
    }
}

impl PlexSource {
    pub(crate) fn new(id: String, name: String, principal: String, routes: Arc<Routes>) -> Self {
        Self { id, name, principal, routes, search_cache: Mutex::new(None) }
    }

    fn get(&self, path: &str, query: &[(&str, String)]) -> Result<Value> {
        self.routes.get(path, query).map_err(ApiError::into_media)
    }

    /// 本地模糊搜索：title + titleSort。Plex 的 /hubs/search 不索引 titleSort，
    /// 所以拼音首字母（用户写在排序标题里）只能在这里匹配。
    fn local_search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let needle = normalize(query);
        if needle.is_empty() {
            return Ok(Vec::new());
        }
        let mut cache = self.search_cache.lock().map_err(|_| invalid())?;
        let refresh = cache.as_ref().is_none_or(|value| {
            value.fetched.elapsed() >= Duration::from_secs(300)
        });
        if refresh {
            let entries = self.fetch_search_catalog()?;
            *cache = Some(SearchCache { fetched: Instant::now(), entries });
        }
        let mut matched: Vec<(u8, MediaItem)> = cache
            .as_ref()
            .map(|value| value.entries.as_slice())
            .unwrap_or(&[])
            .iter()
            .filter_map(|entry| {
                match_score(&needle, &entry.title_norm, &entry.sort_norm)
                    .map(|score| (score, entry.item.clone()))
            })
            .collect();
        matched.sort_by(|left, right| {
            left.0.cmp(&right.0).then_with(|| left.1.title.cmp(&right.1.title))
        });
        Ok(matched.into_iter().map(|(_, item)| item).take(50).collect())
    }

    fn fetch_search_catalog(&self) -> Result<Vec<SearchEntry>> {
        let libraries = self.libraries()?;
        let mut entries = Vec::new();
        for library in libraries {
            let kind = if library.category == "movie" { "1" } else { "2" };
            let mut offset = 0i64;
            loop {
                let response = self.get(
                    &format!("/library/sections/{}/all", library.id),
                    &[
                        ("type", kind.to_owned()),
                        ("sort", "titleSort:asc".to_owned()),
                        ("X-Plex-Container-Start", offset.to_string()),
                        ("X-Plex-Container-Size", "500".to_owned()),
                    ],
                )?;
                let data = container(&response)?;
                let raw = rows(data, "Metadata")?;
                if raw.is_empty() {
                    break;
                }
                for row in raw {
                    let Some(item) = item(&self.id, row) else { continue; };
                    let title = required(row, "title")
                        .map(str::to_owned)
                        .unwrap_or_else(|| item.title.clone());
                    let sort = text(row, "titleSort").unwrap_or_else(|| title.clone());
                    entries.push(SearchEntry {
                        item,
                        title_norm: normalize(&title),
                        sort_norm: normalize(&sort),
                    });
                }
                offset += raw.len() as i64;
                let total = number(&data["totalSize"]).and_then(|value| i64::try_from(value).ok());
                if raw.len() < 500 || total.is_some_and(|total| offset >= total) || offset >= 20_000 {
                    break;
                }
            }
        }
        Ok(entries)
    }

    fn page(&self, target: BrowseTarget<'_>, page: i32, size: i32, query: &ListQuery) -> Result<Paged<MediaItem>> {
        let page = page.max(1);
        let size = size.clamp(1, 200);
        let offset = i64::from(page - 1) * i64::from(size);
        let window = fetch_page(&self.routes,&self.id,target,offset,size,query).map_err(ApiError::into_media)?;
        Ok(Paged { items:window.items,total:window.total.unwrap_or(window.next.unwrap_or(offset)),page,page_size:size })
    }

}

pub(crate) enum BrowseTarget<'a> { Library(&'a str), Parent(&'a str) }

pub(crate) struct PageWindow {
    pub items: Vec<MediaItem>,
    pub next: Option<i64>,
    pub(crate) incomplete: bool,
    total: Option<i64>,
}

pub(crate) fn fetch_page(routes: &Routes, source_id: &str, target: BrowseTarget<'_>, offset: i64,
    size: i32, query: &ListQuery,
) -> std::result::Result<PageWindow,ApiError> {
    let path = match target {
        BrowseTarget::Library(library) => format!("/library/sections/{}/all",path_id(library).map_err(provider_error)?),
        BrowseTarget::Parent(id) => {
            let path = if query.recursive { "allLeaves" } else { "children" };
            format!("/library/metadata/{}/{path}",path_id(id).map_err(provider_error)?)
        }
    };
    let mut parameters = vec![("X-Plex-Container-Start",offset.to_string()),("X-Plex-Container-Size",size.to_string())];
    if let Some(genre) = &query.genre { parameters.push(("genre",genre.clone())); }
    if let Some(sort) = query.sort.as_deref().and_then(|name| match name {
        "name" => Some("titleSort"), "added" => Some("addedAt"), "release" => Some("originallyAvailableAt"),
        "rating" => Some("rating"), "episode" => Some("index"), _ => None,
    }) { parameters.push(("sort",format!("{sort}:{}",if query.descending { "desc" } else { "asc" }))); }
    let response = routes.get(&path,&parameters)?;
    let data = container(&response).map_err(provider_error)?;
    let raw = rows(data,"Metadata").map_err(provider_error)?;
    let end = offset + raw.len() as i64;
    if !raw.is_empty() && number(&data["offset"]).is_some_and(|actual| actual != offset as u64) {
        return Err(ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned a page for a different offset"));
    }
    if raw.len() > size as usize {
        return Err(ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned more items than requested"));
    }
    let total = number(&data["totalSize"]).and_then(|value| i64::try_from(value).ok());
    let next = (!raw.is_empty() && total.is_none_or(|total| end < total)).then_some(end);
    let items: Vec<_> = raw.iter().filter_map(|row| item(source_id,row)).filter(|item| query.kinds.is_empty() || query.kinds.iter().any(|kind| match kind.as_str() {
        "movie" => item.kind == MediaKind::Movie, "tv" => item.kind == MediaKind::Series,
        "episode" => item.kind == MediaKind::Episode, "folder" => item.kind == MediaKind::Folder, _ => false,
    })).collect();
    let incomplete = (query.kinds.is_empty() && items.len() != raw.len())
        || total.is_some_and(|total| (raw.is_empty() && offset < total) || (!raw.is_empty() && end > total));
    Ok(PageWindow { items, next, total, incomplete })
}

fn item(source_id: &str, row: &Value) -> Option<MediaItem> {
        let duration = number(&row["duration"]);
        let progress = match (number(&row["viewOffset"]), duration) {
            (Some(position), Some(length)) if length > 0 => (position as f64 / length as f64).clamp(0.0, 1.0),
            _ => 0.0,
        };
        let kind = kind(row);
        Some(MediaItem { id:identifier(&row["ratingKey"])?, title:required(row,"title")?.into(), kind,
            source_id:source_id.into(), poster_path:text(row,"thumb"), parent_id:identifier(&row["parentRatingKey"]),
            parent_title:text(row,"parentTitle"), year:positive_int(row,"year"), runtime_seconds:duration.map(|ms| ms / 1000),
            progress, is_favorite:false, overview:text(row,"summary"), resolution:None, last_played:row["lastViewedAt"].as_i64(),
            season_number:if kind == MediaKind::Season { positive_int(row,"index") } else { positive_int(row,"parentIndex") },
            episode_number:if kind == MediaKind::Episode { positive_int(row,"index") } else { None },
            episode_count:positive_int(row,"leafCount"), local_episode_count:None,
            season_count:if kind == MediaKind::Series { positive_int(row,"childCount") } else { None },
            rating:rating(row), release_date:text(row,"originallyAvailableAt"), status:None,
            backdrop_path:text(row,"art"), single_child_id:None, sources:Vec::new() })
    }

fn kind(value: &Value) -> MediaKind {
    match value["type"].as_str() { Some("show") => MediaKind::Series, Some(value) => MediaKind::from_raw(value), None => MediaKind::Unknown }
}
pub(super) fn container(response: &Value) -> Result<&Value> {
    response.get("MediaContainer").filter(|value| value.is_object()).ok_or_else(invalid)
}
pub(super) fn rows<'a>(object: &'a Value, name: &str) -> Result<&'a [Value]> {
    match object.get(name) { Some(Value::Array(items)) => Ok(items), None => Ok(&[]), _ => Err(invalid()) }
}
pub(super) fn detail_item<'a>(response: &'a Value, id: &str) -> Result<&'a Value> {
    rows(container(response)?,"Metadata")?.iter().find(|item| identifier(&item["ratingKey"]).as_deref() == Some(id)).ok_or_else(|| {
        ApiError::new("NOT_FOUND","Plex item is not visible to this account").into_media()
    })
}
pub(super) fn identifier(value: &Value) -> Option<String> {
    value.as_str().filter(|value| !value.is_empty()).map(str::to_owned).or_else(|| value.as_u64().map(|number| number.to_string()))
}
pub(super) fn required<'a>(value: &'a Value, field: &str) -> Option<&'a str> { value.get(field)?.as_str().filter(|field| !field.is_empty()) }
fn text(value: &Value, field: &str) -> Option<String> { required(value,field).map(str::to_owned) }
pub(super) fn number(value: &Value) -> Option<u64> { value.as_u64().or_else(|| value.as_str()?.parse().ok()) }
fn positive_int(value: &Value, field: &str) -> Option<i32> { i32::try_from(number(value.get(field)?)?).ok().filter(|number| *number > 0) }
fn rating(value: &Value) -> Option<f64> { value["rating"].as_f64().filter(|rating| (0.0..=10.0).contains(rating)) }
pub(super) fn guid(value: &Value, prefix: &str) -> Option<String> {
    value["Guid"].as_array()?.iter().find_map(|guid| guid["id"].as_str()?.strip_prefix(prefix).map(str::to_owned))
}
pub(super) fn path_id(id: &str) -> Result<&str> {
    if id.is_empty() || id.len() > 2048 || matches!(id,"."|"..") || id.contains(['/','\\','?','#','%']) || id.chars().any(char::is_control) {
        Err(ApiError::invalid("provider_item_id").into_media())
    } else { Ok(id) }
}
fn invalid() -> crate::MediaError { ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned an invalid media response").into_media() }

fn normalize(value: &str) -> String {
    value.chars()
        .flat_map(char::to_lowercase)
        .filter(|character| character.is_alphanumeric())
        .collect()
}

/// 0 = 完全相等，1 = 前缀，2 = 子串，3 = 按顺序的子序列。输入必须已 normalize。
fn match_score(needle: &str, title: &str, sort: &str) -> Option<u8> {
    if needle.is_empty() {
        return None;
    }
    if title == needle || sort == needle {
        return Some(0);
    }
    if title.starts_with(needle) || sort.starts_with(needle) {
        return Some(1);
    }
    if title.contains(needle) || sort.contains(needle) {
        return Some(2);
    }
    None
}

#[cfg(test)]
mod search_tests {
    use super::{match_score, normalize};

    #[test]
    fn pinyin_initials_in_sort_title_match() {
        let needle = normalize("axcw");
        assert_eq!(match_score(&needle, &normalize("爱笑会议室"), &normalize("axcw")), Some(0));
        assert_eq!(match_score(&normalize("axc"), &normalize("爱笑会议室"), &normalize("axcw")), Some(1));
        assert_eq!(match_score(&normalize("axs"), &normalize("爱笑会议室"), &normalize("axhys")), None);
    }

    #[test]
    fn title_substring_and_normalization_match() {
        assert_eq!(match_score(&normalize("笑会"), &normalize("爱笑会议室"), &normalize("")), Some(2));
        assert_eq!(normalize("The Matrix"), "thematrix");
        assert_eq!(match_score(&normalize("matrix"), &normalize("The Matrix"), &normalize("")), Some(2));
    }

    #[test]
    fn unrelated_query_does_not_match() {
        assert_eq!(match_score(&normalize("zzz"), &normalize("爱笑会议室"), &normalize("axcw")), None);
    }
}
