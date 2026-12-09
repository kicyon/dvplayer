//! Plex intro/credits markers and chapters.
//!
//! Plex stores these offsets on the metadata item (item/edition scope), not on
//! a playback part. This module validates the provider ranges, keeps unknown
//! types as diagnostics, and never treats a marker array as proof of a Plex
//! Pass entitlement. DVPlayer's own manual skip marks are a separate source and
//! are not merged here.
//!
//! 状态：有意先行合入的 v2 基础设施，当前未接线（never-used 警告属预期）。
//! 校验与诊断逻辑已实现并带自带测试，后续 PR 接入播放器时再启用。

use serde::Serialize;
use serde_json::{json, Value};

use super::error::ApiError;
use super::error::validate_id;
use super::error::provider_error;
use super::types::MediaRef;

use super::mapping::{detail_item, identifier, number, rows};
use super::routes::Routes;

const MAX_MARKERS: usize = 1000;
const MAX_CHAPTERS: usize = 10_000;
const MAX_EXACT_MS: u64 = 9_007_199_254_740_991;

/// Exact edition/version selection used to read markers. Provider offsets are
/// item-global, so a validated selection is sufficient without inventing
/// part-local offsets.
#[derive(Clone)]
pub(crate) struct Scope {
    pub media_ref: MediaRef,
    pub edition_id: String,
    pub version_id: String,
    pub part_id: String,
}

impl Scope {
    pub(crate) fn validate(&self) -> Result<(), ApiError> {
        self.media_ref.validate()?;
        validate_id(&self.edition_id, 512, "payload.selection.edition_id")?;
        validate_id(&self.version_id, 512, "payload.selection.version_id")?;
        validate_id(&self.part_id, 512, "payload.selection.part_id")
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum MarkerKind {
    Intro,
    Credits,
}

impl MarkerKind {
    fn as_str(self) -> &'static str {
        match self {
            Self::Intro => "intro",
            Self::Credits => "credits",
        }
    }

    fn from_provider(value: &str) -> Option<Self> {
        match value {
            "intro" => Some(Self::Intro),
            "credits" => Some(Self::Credits),
            _ => None,
        }
    }
}

#[derive(Clone, Debug)]
pub(crate) struct Marker {
    pub marker_id: String,
    pub kind: MarkerKind,
    pub start_ms: u64,
    pub end_ms: u64,
    pub final_marker: Option<bool>,
    pub active: bool,
    pub inactive_reason: Option<&'static str>,
}

#[derive(Clone, Debug)]
pub(crate) struct Chapter {
    pub marker_id: Option<String>,
    pub title: Option<String>,
    pub start_ms: u64,
    pub end_ms: u64,
    pub active: bool,
    pub inactive_reason: Option<&'static str>,
}

#[derive(Clone, Debug)]
pub(crate) struct Ignored {
    pub marker_id: Option<String>,
    pub raw_type: Option<String>,
    pub source: &'static str,
    pub reason: &'static str,
    pub start_ms: Option<u64>,
    pub end_ms: Option<u64>,
}

#[derive(Clone, Debug)]
pub(crate) struct MarkerSet {
    pub edition_id: String,
    pub duration_ms: Option<u64>,
    pub part_id: Option<String>,
    pub part_offset_ms: Option<u64>,
    pub markers: Vec<Marker>,
    pub chapters: Vec<Chapter>,
    pub ignored: Vec<Ignored>,
    pub inactive_reason: Option<&'static str>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub(crate) struct SkipAction {
    pub marker_id: String,
    pub kind: &'static str,
    pub skip_to_ms: u64,
    pub starts_next_episode: bool,
}

impl MarkerSet {
    /// Keep the parsed ranges for diagnostics but disable every action until
    /// the exact timeline/part selection is verified.
    pub(crate) fn deactivate(&mut self, reason: &'static str) {
        for marker in &mut self.markers {
            marker.active = false;
            marker.inactive_reason = Some(reason);
        }
        for chapter in &mut self.chapters {
            chapter.active = false;
            chapter.inactive_reason = Some(reason);
        }
        self.inactive_reason = Some(reason);
    }

    /// A non-final credits marker only advances to that segment's end. A final
    /// credits marker also stops at its end; the existing play queue decides
    /// whether the next episode starts. No marker ever starts the next episode
    /// here.
    pub(crate) fn skip_at(&self, position_ms: u64) -> Option<SkipAction> {
        if self.duration_ms.is_none() {
            return None;
        }
        self.markers.iter()
            .filter(|marker| marker.active)
            .filter(|marker| marker.start_ms <= position_ms && position_ms < marker.end_ms)
            .max_by_key(|marker| marker.start_ms)
            .map(|marker| SkipAction {
                marker_id: marker.marker_id.clone(),
                kind: marker.kind.as_str(),
                skip_to_ms: marker.end_ms,
                starts_next_episode: false,
            })
    }

    pub(crate) fn to_json(&self) -> Value {
        let markers = self.markers.iter().map(|marker| json!({
            "marker_id": marker.marker_id,
            "type": marker.kind.as_str(),
            "origin": "provider",
            "source": "plex_marker",
            "edition_id": self.edition_id,
            "part_id": Value::Null,
            "time_scope": "edition",
            "start_ms": marker.start_ms,
            "end_ms": marker.end_ms,
            "final": marker.final_marker,
            "active": marker.active,
            "inactive_reason": marker.inactive_reason,
            "action": if marker.active { "skip" } else { "none" },
            "skip_to_ms": if marker.active { Some(marker.end_ms) } else { None },
            "starts_next_episode": false
        })).collect::<Vec<_>>();
        let chapters = self.chapters.iter().map(|chapter| json!({
            "marker_id": chapter.marker_id,
            "type": "chapter",
            "origin": "provider",
            "source": "plex_chapter",
            "edition_id": self.edition_id,
            "part_id": Value::Null,
            "time_scope": "edition",
            "title": chapter.title,
            "start_ms": chapter.start_ms,
            "end_ms": chapter.end_ms,
            "active": chapter.active,
            "inactive_reason": chapter.inactive_reason,
            "action": if chapter.active { "seek" } else { "none" },
            "seek_to_ms": if chapter.active { Some(chapter.start_ms) } else { None }
        })).collect::<Vec<_>>();
        let ignored = self.ignored.iter().map(|item| json!({
            "marker_id": item.marker_id,
            "type": item.raw_type,
            "origin": "provider",
            "source": item.source,
            "reason": item.reason,
            "start_ms": item.start_ms,
            "end_ms": item.end_ms
        })).collect::<Vec<_>>();
        let supported = self.markers.iter().any(|marker| marker.active)
            || self.chapters.iter().any(|chapter| chapter.active);
        let inactive = self.markers.iter().any(|marker| !marker.active)
            || self.chapters.iter().any(|chapter| !chapter.active);
        let capability = if supported {
            json!({"state": "supported", "reason_code": Value::Null,
                   "source": "plex_metadata", "detail": "Item-scoped markers; Plex Pass entitlement is not inferred"})
        } else if let Some(reason) = self.inactive_reason {
            json!({"state": "unknown", "reason_code": reason,
                   "source": "plex_metadata", "detail": "Marker actions stay disabled until the exact item timeline and selected part are verified"})
        } else if inactive {
            json!({"state": "unknown", "reason_code": "TIMELINE_DURATION_UNKNOWN",
                   "source": "plex_metadata", "detail": "Markers were returned without a verifiable item duration"})
        } else if !self.ignored.is_empty() {
            json!({"state": "unknown", "reason_code": "NO_SUPPORTED_MARKERS",
                   "source": "plex_metadata", "detail": "The provider returned only invalid or unknown marker types"})
        } else {
            json!({"state": "unknown", "reason_code": "MARKERS_NOT_RETURNED",
                   "source": "plex_metadata", "detail": "The metadata response did not include markers or chapters"})
        };
        json!({
            "edition_id": self.edition_id,
            "duration_ms": self.duration_ms,
            "part_id": self.part_id,
            "part_offset_ms": self.part_offset_ms,
            "markers": markers,
            "chapters": chapters,
            "ignored": ignored,
            "capability": capability
        })
    }
}

/// Fetch item metadata with the optional marker/chapter fields and parse it.
/// These optional query parameters are best-effort: absence of the arrays is
/// reported as `unknown`, never as an unsupported entitlement conclusion.
pub(crate) fn list(routes: &Routes, scope: &Scope) -> Result<Value, ApiError> {
    scope.validate()?;
    let item_id = path_id(&scope.media_ref.item_id)?;
    let expected_edition = format!("plex-edition-{item_id}");
    if scope.edition_id != expected_edition {
        return Err(ApiError::new("VARIANT_GONE", "The selected Plex edition no longer matches this item timeline"));
    }
    let generation = routes.generation()?;
    let route = routes.pick(false)?;
    let path = format!("/library/metadata/{item_id}");
    let parameters = [("includeMarkers", "1".to_owned()), ("includeChapters", "1".to_owned())];
    let response = routes.get_at(&route, &path, &parameters)?;
    let item = detail_item(&response, item_id).map_err(provider_error)?;
    let selection = selection(item, scope)?;
    let mut set = parse(item, &scope.edition_id, selection.item_duration)?;
    set.part_id = Some(scope.part_id.clone());
    // Only a fully verified selection may advertise a usable part offset;
    // marker actions for multi-encode/unknown-offset items stay diagnostic.
    set.part_offset_ms = selection.inactive_reason.is_none().then_some(selection.part_offset_ms).flatten();
    if let Some(reason) = selection.inactive_reason {
        set.deactivate(reason);
    }
    routes.ensure_generation(generation)?;
    Ok(set.to_json())
}

struct SelectionState {
    item_duration: Option<u64>,
    part_offset_ms: Option<u64>,
    inactive_reason: Option<&'static str>,
}

/// Verify the exact Media.id/Part.id from the same metadata response. Marker
/// offsets stay item-global, but actions are disabled when the item has
/// multiple encodes or the selected part's item-global offset cannot be
/// proven. Missing version/part is a stale selection, not empty marker data.
fn selection(item: &Value, scope: &Scope) -> Result<SelectionState, ApiError> {
    let media = rows(item, "Media").map_err(provider_error)?;
    if media.len() > MAX_MARKERS {
        return Err(invalid());
    }
    let mut matches = media.iter().filter(|media| identifier(&media["id"]).as_deref() == Some(scope.version_id.as_str()));
    let media = matches.next().ok_or_else(variant_gone)?;
    if matches.next().is_some() {
        return Err(invalid());
    }
    let parts = rows(media, "Part").map_err(provider_error)?;
    if parts.len() > MAX_CHAPTERS {
        return Err(invalid());
    }
    let mut matches = parts.iter().enumerate().filter(|(_, part)| {
        identifier(&part["id"]).as_deref() == Some(scope.part_id.as_str())
    });
    let (part_index, _) = matches.next().ok_or_else(variant_gone)?;
    if matches.next().is_some() {
        return Err(invalid());
    }
    let offset = parts[..part_index].iter().try_fold(0u64, |offset, part| {
        let duration = number(&part["duration"]).filter(|duration| *duration > 0 && *duration <= MAX_EXACT_MS)?;
        offset.checked_add(duration).filter(|value| *value <= MAX_EXACT_MS)
    });
    let item_duration = number(&item["duration"]).filter(|duration| *duration > 0 && *duration <= MAX_EXACT_MS)
        .or_else(|| media_count_is_one(item).then(|| parts_total(parts)).flatten());
    let inactive_reason = if !media_count_is_one(item) {
        Some("TIMELINE_UNVERIFIED")
    } else if offset.is_none() {
        Some("TIMELINE_OFFSET_UNKNOWN")
    } else if item_duration.is_none() {
        Some("TIMELINE_DURATION_UNKNOWN")
    } else {
        None
    };
    Ok(SelectionState { item_duration, part_offset_ms: offset, inactive_reason })
}

fn media_count_is_one(item: &Value) -> bool {
    item.get("Media").and_then(Value::as_array).is_some_and(|media| media.len() == 1)
}

fn parts_total(parts: &[Value]) -> Option<u64> {
    parts.iter().try_fold(0u64, |total, part| {
        let duration = number(&part["duration"]).filter(|duration| *duration > 0 && *duration <= MAX_EXACT_MS)?;
        total.checked_add(duration).filter(|value| *value <= MAX_EXACT_MS)
    }).filter(|total| *total > 0)
}

fn variant_gone() -> ApiError {
    ApiError::new("VARIANT_GONE", "The selected Plex edition, version or part no longer exists")
}

/// Parse an already-loaded metadata item. `duration_ms` is the item's total
/// duration; when it is missing the markers are cached but inactive.
pub(crate) fn parse(item: &Value, edition_id: &str, duration_ms: Option<u64>) -> Result<MarkerSet, ApiError> {
    validate_id(edition_id, 512, "payload.selection.edition_id")?;
    let duration_ms = duration_ms.filter(|duration| *duration > 0 && *duration <= MAX_EXACT_MS);
    let raw_markers = rows(item, "Marker").map_err(provider_error)?;
    if raw_markers.len() > MAX_MARKERS {
        return Err(invalid());
    }
    let mut markers = Vec::with_capacity(raw_markers.len());
    let mut ignored = Vec::new();
    for marker in raw_markers {
        let start = number(&marker["startTimeOffset"]);
        let end = number(&marker["endTimeOffset"]);
        let marker_id = identifier(&marker["id"]);
        let raw_type = marker["type"].as_str().filter(|value| !value.is_empty()).map(str::to_owned);
        let Some(start_ms) = start else {
            ignored.push(Ignored { marker_id, raw_type, source: "plex_marker", reason: "MISSING_START", start_ms: None, end_ms: end });
            continue;
        };
        let Some(end_ms) = end else {
            ignored.push(Ignored { marker_id, raw_type, source: "plex_marker", reason: "MISSING_END", start_ms: Some(start_ms), end_ms: None });
            continue;
        };
        if end_ms <= start_ms || end_ms > MAX_EXACT_MS {
            ignored.push(Ignored { marker_id, raw_type, source: "plex_marker", reason: "INVALID_RANGE", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        }
        let Some(marker_id) = marker_id else {
            ignored.push(Ignored { marker_id: None, raw_type, source: "plex_marker", reason: "MISSING_ID", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        };
        let Some(raw_type) = raw_type else {
            ignored.push(Ignored { marker_id: Some(marker_id), raw_type: None, source: "plex_marker", reason: "MISSING_TYPE", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        };
        let Some(kind) = MarkerKind::from_provider(&raw_type) else {
            ignored.push(Ignored { marker_id: Some(marker_id), raw_type: Some(raw_type), source: "plex_marker", reason: "UNKNOWN_TYPE", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        };
        if duration_ms.is_some_and(|duration| end_ms > duration) {
            ignored.push(Ignored { marker_id: Some(marker_id), raw_type: Some(raw_type), source: "plex_marker", reason: "OUT_OF_RANGE", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        }
        let active = duration_ms.is_some();
        markers.push(Marker {
            marker_id,
            kind,
            start_ms,
            end_ms,
            final_marker: marker["final"].as_bool(),
            active,
            inactive_reason: (!active).then_some("DURATION_UNKNOWN"),
        });
    }

    let raw_chapters = rows(item, "Chapter").map_err(provider_error)?;
    if raw_chapters.len() > MAX_CHAPTERS {
        return Err(invalid());
    }
    let mut chapters = Vec::with_capacity(raw_chapters.len());
    for chapter in raw_chapters {
        let marker_id = identifier(&chapter["id"]);
        let title = chapter["title"].as_str().filter(|value| !value.is_empty()).map(str::to_owned);
        let start = number(&chapter["startTimeOffset"]);
        let end = number(&chapter["endTimeOffset"]);
        let (Some(start_ms), Some(end_ms)) = (start, end) else {
            ignored.push(Ignored { marker_id, raw_type: Some("chapter".into()), source: "plex_chapter", reason: "MISSING_RANGE", start_ms: start, end_ms: end });
            continue;
        };
        if end_ms <= start_ms || end_ms > MAX_EXACT_MS {
            ignored.push(Ignored { marker_id, raw_type: Some("chapter".into()), source: "plex_chapter", reason: "INVALID_RANGE", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        }
        if duration_ms.is_some_and(|duration| end_ms > duration) {
            ignored.push(Ignored { marker_id, raw_type: Some("chapter".into()), source: "plex_chapter", reason: "OUT_OF_RANGE", start_ms: Some(start_ms), end_ms: Some(end_ms) });
            continue;
        }
        let active = duration_ms.is_some();
        chapters.push(Chapter { marker_id, title, start_ms, end_ms, active,
            inactive_reason: (!active).then_some("DURATION_UNKNOWN") });
    }

    Ok(MarkerSet { edition_id: edition_id.to_owned(), duration_ms, part_id: None, part_offset_ms: None,
        markers, chapters, ignored,
        inactive_reason: duration_ms.is_none().then_some("TIMELINE_DURATION_UNKNOWN") })
}

fn path_id(id: &str) -> Result<&str, ApiError> {
    if id.is_empty() || id.len() > 2048 || matches!(id, "." | "..") || id.contains(['/', '\\', '?', '#', '%'])
        || id.chars().any(char::is_control)
    {
        Err(ApiError::invalid("payload.media_ref.item_id"))
    } else {
        Ok(id)
    }
}

fn invalid() -> ApiError {
    ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned invalid marker metadata")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(duration: Option<u64>) -> Value {
        let mut item = json!({
            "ratingKey": "101",
            "duration": duration,
            "Marker": [
                {"id": 1, "type": "intro", "startTimeOffset": 10000, "endTimeOffset": 90000},
                {"id": 2, "type": "credits", "startTimeOffset": 6600000, "endTimeOffset": 6900000, "final": false},
                {"id": 3, "type": "credits", "startTimeOffset": 7100000, "endTimeOffset": 7200000, "final": true},
                {"id": 4, "type": "credits", "startTimeOffset": 7300000, "endTimeOffset": 7400000, "final": true},
                {"id": 5, "type": "unknown-future", "startTimeOffset": 600000, "endTimeOffset": 610000}
            ],
            "Chapter": [
                {"id": 1, "title": "序章", "startTimeOffset": 0, "endTimeOffset": 600000},
                {"id": 2, "title": "返航", "startTimeOffset": 600000, "endTimeOffset": 1200000}
            ]
        });
        if duration.is_none() {
            item.as_object_mut().unwrap().remove("duration");
        }
        item
    }

    #[test]
    fn fixture_maps_three_usable_markers_and_two_diagnostics() {
        let set = parse(&item(Some(7_200_000)), "plex-edition-101", Some(7_200_000)).ok().unwrap();
        let ids = set.markers.iter().map(|marker| marker.marker_id.as_str()).collect::<Vec<_>>();
        assert_eq!(ids, ["1", "2", "3"]);
        let ignored = set.ignored.iter().map(|item| (item.marker_id.as_deref(), item.reason)).collect::<Vec<_>>();
        assert_eq!(ignored, [(Some("4"), "OUT_OF_RANGE"), (Some("5"), "UNKNOWN_TYPE")]);
        assert_eq!(set.markers[0].kind, MarkerKind::Intro);
        assert_eq!(set.markers[1].kind, MarkerKind::Credits);
        assert_eq!(set.markers[1].final_marker, Some(false));
        assert_eq!(set.markers[2].final_marker, Some(true));
    }

    #[test]
    fn first_credits_stops_at_its_end_and_never_starts_next_episode() {
        let set = parse(&item(Some(7_200_000)), "plex-edition-101", Some(7_200_000)).ok().unwrap();
        let action = set.skip_at(6_700_000).unwrap();
        assert_eq!(action.marker_id, "2");
        assert_eq!(action.kind, "credits");
        assert_eq!(action.skip_to_ms, 6_900_000);
        assert!(!action.starts_next_episode);
        assert_eq!(set.skip_at(6_900_000), None);
        let final_action = set.skip_at(7_150_000).unwrap();
        assert_eq!(final_action.marker_id, "3");
        assert_eq!(final_action.skip_to_ms, 7_200_000);
        assert!(!final_action.starts_next_episode);
        assert_eq!(set.skip_at(7_250_000), None);
    }

    #[test]
    fn unknown_marker_type_is_diagnostic_only() {
        let set = parse(&item(Some(7_200_000)), "plex-edition-101", Some(7_200_000)).ok().unwrap();
        assert_eq!(set.skip_at(600_500), None);
        let unknown = set.ignored.iter().find(|item| item.marker_id.as_deref() == Some("5")).unwrap();
        assert_eq!(unknown.raw_type.as_deref(), Some("unknown-future"));
        assert_eq!(unknown.reason, "UNKNOWN_TYPE");
    }

    #[test]
    fn missing_duration_caches_markers_but_keeps_them_inactive() {
        let set = parse(&item(None), "plex-edition-101", None).ok().unwrap();
        // Without an item duration marker 4 (7300000..7400000) cannot yet be
        // proven out of range, so it is cached too; no action is enabled.
        assert_eq!(set.markers.len(), 4);
        assert!(set.markers.iter().all(|marker| !marker.active));
        assert!(set.markers.iter().any(|marker| marker.marker_id == "4"));
        assert!(set.chapters.iter().all(|chapter| !chapter.active));
        assert_eq!(set.skip_at(6_700_000), None);
        let json = set.to_json();
        assert_eq!(json["capability"]["state"], "unknown");
        assert_eq!(json["capability"]["reason_code"], "TIMELINE_DURATION_UNKNOWN");
        assert_eq!(json["markers"][0]["action"], "none");
    }

    #[test]
    fn out_of_range_marker_is_not_active() {
        let mut value = item(Some(7_200_000));
        value["Marker"] = json!([{"id": 9, "type": "credits", "startTimeOffset": 7_100_000, "endTimeOffset": 7_300_000}]);
        let set = parse(&value, "plex-edition-101", Some(7_200_000)).ok().unwrap();
        assert!(set.markers.is_empty());
        assert_eq!(set.ignored[0].reason, "OUT_OF_RANGE");
        assert_eq!(set.skip_at(7_150_000), None);
    }

    #[test]
    fn inverted_and_missing_fields_are_diagnostics_not_actions() {
        let mut value = item(Some(7_200_000));
        value["Marker"] = json!([
            {"id": 1, "type": "intro", "startTimeOffset": 500, "endTimeOffset": 500},
            {"id": 2, "type": "credits", "startTimeOffset": 1000},
            {"id": 3, "type": "intro", "endTimeOffset": 2000},
            {"type": "intro", "startTimeOffset": 3000, "endTimeOffset": 4000}
        ]);
        let set = parse(&value, "plex-edition-101", Some(7_200_000)).ok().unwrap();
        assert!(set.markers.is_empty());
        let reasons = set.ignored.iter().map(|item| item.reason).collect::<Vec<_>>();
        assert_eq!(reasons, ["INVALID_RANGE", "MISSING_END", "MISSING_START", "MISSING_ID"]);
    }

    #[test]
    fn chapters_are_a_separate_source_and_seek_to_start() {
        let set = parse(&item(Some(7_200_000)), "plex-edition-101", Some(7_200_000)).ok().unwrap();
        let json = set.to_json();
        assert_eq!(json["chapters"][0]["source"], "plex_chapter");
        assert_eq!(json["chapters"][0]["type"], "chapter");
        assert_eq!(json["chapters"][0]["title"], "序章");
        assert_eq!(json["chapters"][0]["seek_to_ms"], 0);
        assert_eq!(json["markers"][0]["source"], "plex_marker");
        assert_eq!(json["markers"][0]["part_id"], Value::Null);
        assert_eq!(json["markers"][0]["time_scope"], "edition");
        assert_eq!(json["markers"].as_array().unwrap()[1]["starts_next_episode"], false);
        assert_eq!(json["capability"]["state"], "supported");
        assert_eq!(json["capability"]["source"], "plex_metadata");
        assert_eq!(json["part_id"], Value::Null);
        assert_eq!(json["part_offset_ms"], Value::Null);
    }

    #[test]
    fn list_style_output_carries_the_requested_part_and_verified_offset() {
        let mut set = parse(&item(Some(7_200_000)), "plex-edition-101", Some(7_200_000)).ok().unwrap();
        set.part_id = Some("122".into());
        set.part_offset_ms = Some(3_600_000);
        let json = set.to_json();
        assert_eq!(json["part_id"], "122");
        assert_eq!(json["part_offset_ms"], 3_600_000);
        assert_eq!(json["markers"][0]["time_scope"], "edition");
        assert_eq!(json["markers"][0]["part_id"], Value::Null);
    }

    #[test]
    fn malformed_marker_array_is_a_provider_error() {
        let mut value = item(Some(7_200_000));
        value["Marker"] = json!({"id": 1});
        assert_eq!(parse(&value, "plex-edition-101", Some(7_200_000)).err().unwrap().code, "PROVIDER_RESPONSE_INVALID");
        value["Marker"] = json!([{"id": 1, "type": "intro", "startTimeOffset": "bad", "endTimeOffset": 10}]);
        let set = parse(&value, "plex-edition-101", Some(7_200_000)).ok().unwrap();
        assert_eq!(set.ignored[0].reason, "MISSING_START");
    }

    #[test]
    fn missing_arrays_are_unknown_not_a_negative_entitlement_claim() {
        let set = parse(&json!({"ratingKey": "101", "duration": 7_200_000}), "plex-edition-101", Some(7_200_000))
            .ok().unwrap();
        assert!(set.markers.is_empty() && set.chapters.is_empty());
        let json = set.to_json();
        assert_eq!(json["capability"]["state"], "unknown");
        assert_eq!(json["capability"]["reason_code"], "MARKERS_NOT_RETURNED");
    }

    fn selection_item(media: Value) -> Value {
        json!({"ratingKey": "101", "duration": 7_200_000, "Media": media})
    }

    fn media(id: &str, parts: Value) -> Value {
        json!({"id": id, "Part": parts})
    }

    fn selection_scope(version_id: &str, part_id: &str) -> Scope {
        Scope {
            media_ref: MediaRef { source_id: "plex-a".into(), principal_id: "user-a".into(), item_id: "101".into() },
            edition_id: "plex-edition-101".into(),
            version_id: version_id.into(),
            part_id: part_id.into(),
        }
    }

    #[test]
    fn selection_verifies_exact_version_and_multipart_offset() {
        let value = selection_item(json!([media("12", json!([
            {"id": "121", "duration": 3600000},
            {"id": "122", "duration": 3600000}
        ]))]));
        let state = selection(&value, &selection_scope("12", "122")).ok().unwrap();
        assert_eq!(state.item_duration, Some(7_200_000));
        assert_eq!(state.part_offset_ms, Some(3_600_000));
        assert_eq!(state.inactive_reason, None);
        let state = selection(&value, &selection_scope("12", "121")).ok().unwrap();
        assert_eq!(state.part_offset_ms, Some(0));
        assert_eq!(state.inactive_reason, None);
    }

    #[test]
    fn multi_encode_item_keeps_markers_inactive() {
        let value = selection_item(json!([
            media("12", json!([{"id": "121", "duration": 3600000}])),
            media("11", json!([{"id": "111", "duration": 3600000}]))
        ]));
        let state = selection(&value, &selection_scope("12", "121")).ok().unwrap();
        assert_eq!(state.inactive_reason, Some("TIMELINE_UNVERIFIED"));
        let mut set = parse(&value, "plex-edition-101", state.item_duration).ok().unwrap();
        if let Some(reason) = state.inactive_reason { set.deactivate(reason); }
        assert!(set.markers.is_empty() || set.markers.iter().all(|marker| !marker.active));
        assert_eq!(set.to_json()["capability"]["reason_code"], "TIMELINE_UNVERIFIED");
    }

    #[test]
    fn unknown_preceding_part_duration_disables_marker_actions() {
        let value = selection_item(json!([media("12", json!([
            {"id": "121"},
            {"id": "122", "duration": 3600000}
        ]))]));
        let state = selection(&value, &selection_scope("12", "122")).ok().unwrap();
        assert_eq!(state.inactive_reason, Some("TIMELINE_OFFSET_UNKNOWN"));
        let state = selection(&value, &selection_scope("12", "121")).ok().unwrap();
        assert_eq!(state.inactive_reason, None);
    }

    #[test]
    fn stale_version_or_part_is_variant_gone() {
        let value = selection_item(json!([media("12", json!([{"id": "121", "duration": 3600000}]))]));
        assert_eq!(selection(&value, &selection_scope("99", "121")).err().unwrap().code, "VARIANT_GONE");
        assert_eq!(selection(&value, &selection_scope("12", "999")).err().unwrap().code, "VARIANT_GONE");
    }

    #[test]
    fn deactivation_preserves_ranges_for_diagnostics() {
        let mut set = parse(&item(Some(7_200_000)), "plex-edition-101", Some(7_200_000)).ok().unwrap();
        set.deactivate("TIMELINE_UNVERIFIED");
        assert_eq!(set.markers.len(), 3);
        assert!(set.markers.iter().all(|marker| !marker.active));
        assert_eq!(set.markers[1].inactive_reason, Some("TIMELINE_UNVERIFIED"));
        assert!(set.skip_at(6_700_000).is_none());
        let json = set.to_json();
        assert_eq!(json["markers"][1]["start_ms"], 6_600_000);
        assert_eq!(json["markers"][1]["action"], "none");
        assert_eq!(json["capability"]["reason_code"], "TIMELINE_UNVERIFIED");
    }

    #[test]
    fn scope_rejects_bad_identity_before_any_query() {
        let mut scope = selection_scope("11", "111");
        scope.media_ref.source_id = String::new();
        assert_eq!(scope.validate().err().unwrap().code, "INVALID_ARGUMENT");
    }

    #[test]
    fn marker_ids_accept_numeric_and_string_provider_values() {
        let mut value = item(Some(7_200_000));
        value["Marker"] = json!([
            {"id": "marker-a", "type": "intro", "startTimeOffset": 0, "endTimeOffset": 10},
            {"id": 42, "type": "intro", "startTimeOffset": 10, "endTimeOffset": 20}
        ]);
        let set = parse(&value, "plex-edition-101", Some(7_200_000)).ok().unwrap();
        assert_eq!(set.markers[0].marker_id, "marker-a");
        assert_eq!(set.markers[1].marker_id, "42");
    }
}
