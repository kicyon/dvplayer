//! Plex 播放源解析。
//!
//! 上游的 `MediaSource::play_source(item_id)` 只按条目取一条可播地址：这里选
//! 服务器的第一个单文件可播媒体版本，
//! 把 part 的直链连同 `X-Plex-Token` 交给播放器。
//!
//! 从 v2 的同名模块精简而来：v2 还带版本选择（edition / version / part）和
//! 传输决策（transcode / remux），上游接口不需要那些参数，因此只保留
//! 「读 catalog → 选 part → 拼直链 → 带续播点」这条主路径。

use serde_json::Value;

use super::discovery::Candidate;
use super::error::{provider_error, ApiError};
use super::mapping::{detail_item, number, path_id, required, rows};
use super::routes::Routes;

/// 一次播放解析的结果。
pub(crate) struct Played {
    pub url: String,
    pub token: String,
    pub duration_ms: Option<u64>,
    pub start_ms: Option<u64>,
    pub title: String,
    pub overview: Option<String>,
    pub poster_path: Option<String>,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
}

struct Catalog<'a> {
    item: &'a Value,
    media: &'a [Value],
}

impl<'a> Catalog<'a> {
    fn read(item: &'a Value) -> Result<Self, ApiError> {
        let media = rows(item, "Media").map_err(provider_error)?;
        if media.is_empty() {
            return Err(ApiError::new(
                "UNSUPPORTED_CAPABILITY",
                "Plex returned no playable media for this item",
            ));
        }
        Ok(Self { item, media })
    }

    /// v1 PlaySource represents one URL. Never silently play only part 1 of a
    /// stacked movie or seek an item-global offset inside that first part.
    fn select(&self) -> Result<(&'a Value, &'a Value), ApiError> {
        let mut multipart = false;
        for media in self.media {
            let parts = rows(media, "Part").map_err(provider_error)?;
            if parts.len() > 1 {
                multipart = true;
                continue;
            }
            if let Some(part) = parts.first().filter(|part| {
                required(part, "key").is_some_and(|key| key.starts_with("/library/parts/") && !key.contains('?'))
            }) {
                return Ok((media, part));
            }
        }
        Err(ApiError::new(
            "UNSUPPORTED_CAPABILITY",
            if multipart { "Multipart Plex media requires a playback queue, which this player does not support yet" }
            else { "Plex returned no playable part for this item" },
        ))
    }

    /// 续播点（毫秒）：服务器记录的观看位置。
    fn resume_ms(&self) -> Option<u64> {
        number(&self.item["viewOffset"]).filter(|offset| *offset > 0)
    }
}

/// 解析某个 Plex 条目的可播地址。
pub(crate) fn resolve(routes: &Routes, item_id: &str) -> Result<Played, ApiError> {
    let generation = routes.generation()?;
    let route = routes.pick(false)?;
    let response = load(routes, &route, item_id)?;
    let item = detail_item(&response, item_id).map_err(provider_error)?;
    let catalog = Catalog::read(item)?;
    let (media, part) = catalog.select()?;

    // part 的 key 必须是本站的相对路径：Plex 偶尔回绝对 URL 或带查询串的
    // 形式，那些会把 token 拼到错误的位置，直接判为不可播。
    let part_key = required(part, "key")
        .filter(|key| key.starts_with("/library/parts/") && !key.contains('?'))
        .ok_or_else(|| {
            ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned an unusable part path")
        })?;
    let (url, token) = routes.plan_url(&route, part_key)?;
    routes.ensure_generation(generation)?;

    let token = token
        .to_str()
        .map_err(|_| ApiError::internal())?
        .to_string();

    Ok(Played {
        url,
        token,
        duration_ms: number(&media["duration"]).or_else(|| number(&item["duration"])),
        start_ms: catalog.resume_ms(),
        title: required(item, "title").unwrap_or(item_id).to_owned(),
        overview: required(item, "summary").map(str::to_owned),
        poster_path: required(item, "thumb").map(str::to_owned),
        video_codec: required(media, "videoCodec").map(str::to_owned),
        audio_codec: required(media, "audioCodec").map(str::to_owned),
    })
}

fn load(routes: &Routes, route: &Candidate, item: &str) -> Result<Value, ApiError> {
    let path = format!("/library/metadata/{}", path_id(item).map_err(provider_error)?);
    routes.get_at(route, &path, &[])
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn item_with(media: Value) -> Value {
        json!({ "MediaContainer": { "Metadata": [{
            "ratingKey": "1", "title": "x", "duration": 60_000, "viewOffset": 12_000,
            "Media": media,
        }]}})
    }

    #[test]
    fn picks_the_first_media_that_has_a_part() {
        let container = item_with(json!([
            { "id": "1", "duration": 60_000 },
            { "id": "2", "duration": 60_000, "Part": [{ "key": "/library/parts/9/1/file.mkv" }] },
        ]));
        let item = detail_item(&container, "1").unwrap();
        let catalog = Catalog::read(item).unwrap();
        let (media, part) = catalog.select().unwrap();
        assert_eq!(media["id"], "2");
        assert_eq!(part["key"], "/library/parts/9/1/file.mkv");
    }

    #[test]
    fn media_without_parts_is_not_playable() {
        let container = item_with(json!([{ "id": "1" }]));
        let item = detail_item(&container, "1").unwrap();
        let catalog = Catalog::read(item).unwrap();
        assert!(catalog.select().is_err());
    }

    #[test]
    fn multipart_movie_is_not_silently_truncated_to_its_first_part() {
        let container = item_with(json!([{ "id": "1", "Part": [
            { "key": "/library/parts/1/part1.mkv" },
            { "key": "/library/parts/2/part2.mkv" },
        ] }]));
        let item = detail_item(&container, "1").unwrap();
        let error = Catalog::read(item).unwrap().select().err().unwrap();
        assert_eq!(error.code, "UNSUPPORTED_CAPABILITY");
    }

    #[test]
    fn invalid_or_multipart_versions_do_not_hide_a_playable_single_file() {
        let container = item_with(json!([
            { "id": "1", "Part": [{ "file": "missing-key.mkv" }] },
            { "id": "2", "Part": [{ "key": "/library/parts/1/a" }, { "key": "/library/parts/2/b" }] },
            { "id": "3", "Part": [{ "key": "/library/parts/3/file.mkv" }] },
        ]));
        let item = detail_item(&container, "1").unwrap();
        let (media, _) = Catalog::read(item).unwrap().select().unwrap();
        assert_eq!(media["id"], "3");
    }

    #[test]
    fn resume_point_comes_from_the_server_offset() {
        let container = item_with(json!([{ "id": "1", "Part": [{ "key": "/library/parts/1" }] }]));
        let item = detail_item(&container, "1").unwrap();
        let catalog = Catalog::read(item).unwrap();
        assert_eq!(catalog.resume_ms(), Some(12_000));
    }
}
