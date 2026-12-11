//! Plex provider-discovered hubs, collections, playlists and extras.
//!
//! Read-only by contract: every request is a documented PMS `GET`
//! (`/hubs`, `/hubs/items`, `/library/sections`,
//! `/library/sections/{id}/collections`, `/library/collections/{id}/items`,
//! `/library/metadata/{ids}/extras`, `/playlists`, `/playlists/{playlistId}/items`)
//! from <https://developer.plex.tv/pms/>. No provider `key` is returned to a
//! client: rows are addressed through this module's own arguments instead of
//! hardcoding paths the API only happens to expose.
//!
//! Identity rules:
//! * every playable row carries a `MediaRef` pinned to the caller's
//!   `source_id`/`principal_id`; provider payloads can never change either;
//! * provider order is preserved and exposed as `position`, while row identity
//!   comes from the provider (`hubIdentifier`, `ratingKey`,
//!   `playlistItemID`), never from an array index unless the payload has no
//!   identifier at all (`stable_id:false`);
//! * `state` separates `ok`, `empty` (the provider returned the row and it
//!   holds no items), `disabled` (the surface exists but this row is outside
//!   round-one scope, e.g. an audio playlist) and `failed` (that row alone is
//!   malformed).
//!
//! `/hubs`, `/hubs/items` and `/library/metadata/{ids}/extras` document no
//! container paging, so they are bounded rather than paged (`truncated`,
//! `overflow_items`) and report `next_cursor: null`. Collection and playlist
//! contents use the documented `X-Plex-Container-Start/Size` arguments, which
//! PMS accepts as query arguments because every `X-Plex-*` header is also a
//! query argument.
//!
//! 状态：有意先行合入的 v2 基础设施，当前未接线。三端 UI 与播放路径还没有
//! 任何调用，编译期的 never-used 警告属预期现象；接口按上面的契约实现并带
//! 自带测试，后续 PR 再接线。在此之前请勿删除本模块或「清理」这些警告。

use serde_json::{json, Value};

use super::error::ApiError;
use super::error::provider_error;
use super::types::MediaRef;
use crate::MediaKind;

use super::mapping::{container, identifier, number, path_id, rows};
use super::routes::Routes;

const MAX_LIMIT: i32 = 200;
const DEFAULT_LIMIT: i32 = 50;
const MAX_OFFSET: i64 = 100_000 * 200;
const MAX_SECTIONS: usize = 32;
const MAX_EXTRAS: usize = 500;
const MAX_TEXT: usize = 512;
const MAX_LONG_TEXT: usize = 4096;
const MAX_PATH: usize = 2048;
const EXACT_JSON_MAX: u64 = 9_007_199_254_740_991;

/// `media.hubs.list` — payload `{source_id, principal_id, limit?}`.
///
/// `GET /hubs` returns provider-ordered hubs with their first page of items
/// embedded. `limit` is forwarded as the documented `count` argument and also
/// caps the embedded item rows.
pub(crate) fn hubs(
    routes: &Routes,
    source_id: &str,
    principal_id: &str,
    auth_epoch: u64,
    limit: Option<i32>,
) -> Result<Value, ApiError> {
    let size = page_limit(limit)?;
    let response = routes.get("/hubs", &[("count", size.to_string())])?;
    let hubs = hub_rows(&response, source_id, principal_id, size as usize)?;
    let state = if hubs.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "hubs": hubs,
        "state": state,
        "next_cursor": Value::Null,
        "auth_epoch": auth_epoch,
    }))
}

/// `media.hubs.items` — payload `{source_id, principal_id, hub_id, limit?}`.
///
/// `GET /hubs/items?identifier=` is the documented single-hub contents
/// contract. A hub the account cannot see is `NOT_FOUND`, not an empty list.
pub(crate) fn hub_items(
    routes: &Routes,
    source_id: &str,
    principal_id: &str,
    auth_epoch: u64,
    hub_id: &str,
    limit: Option<i32>,
) -> Result<Value, ApiError> {
    let size = page_limit(limit)?;
    let hub_id = bounded(hub_id, 128).ok_or_else(|| ApiError::invalid("payload.hub_id"))?;
    let response = routes.get("/hubs/items", &[("identifier", hub_id.clone()), ("count", size.to_string())])?;
    let container = container(&response).map_err(provider_error)?;
    let raw = rows(container, "Metadata").map_err(provider_error)?;
    let cap = size as usize;
    let mut items = Vec::with_capacity(raw.len().min(cap));
    let mut skipped = 0usize;
    let mut overflow = 0usize;
    for row in raw {
        if items.len() == cap {
            overflow += 1;
            continue;
        }
        match media_entry(row, source_id, principal_id) {
            Some(item) => items.push(item),
            None => skipped += 1,
        }
    }
    let more = container["more"].as_bool().unwrap_or(overflow > 0);
    let state = if items.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "hub_id": hub_id,
        "items": items,
        "state": state,
        "next_cursor": Value::Null,
        "more": more,
        "truncated": overflow > 0,
        "skipped_items": skipped,
        "overflow_items": overflow,
        "auth_epoch": auth_epoch,
    }))
}

/// `media.collections.list` — payload
/// `{source_id, principal_id, library_id?, cursor?, limit?}`.
///
/// The documented collection listing is per section, so without
/// `library_id` this returns one bounded page from every movie/show section in
/// provider order (`cursor` is rejected: cross-section paging is not offered).
/// With `library_id` the cursor is `pms:<offset>` inside that section.
pub(crate) fn collections(
    routes: &Routes,
    source_id: &str,
    principal_id: &str,
    auth_epoch: u64,
    library_id: Option<&str>,
    cursor: Option<&str>,
    limit: Option<i32>,
) -> Result<Value, ApiError> {
    let size = page_limit(limit)?;
    let mut rows = Vec::new();
    let mut failures = Vec::new();
    let mut used = Vec::new();
    let mut skipped = 0usize;
    let mut next = None;
    match library_id {
        Some(id) => {
            let id = safe_provider_id(id).ok_or_else(|| ApiError::invalid("payload.library_id"))?;
            let offset = parse_offset(cursor)?;
            let (items, page_next, dropped) = collection_page(routes, id, offset, size, source_id, principal_id)?;
            used.push(id.to_owned());
            rows.extend(items);
            skipped += dropped;
            next = page_next.map(|end| format!("pms:{end}"));
        }
        None => {
            if cursor.is_some() {
                return Err(ApiError::invalid("payload.cursor"));
            }
            for section in sections(routes)? {
                match collection_page(routes, &section, 0, size, source_id, principal_id) {
                    Ok((items, _, dropped)) => {
                        skipped += dropped;
                        used.push(section);
                        rows.extend(items);
                    }
                    Err(error) => failures.push(json!({"library_id": section, "error": error})),
                }
            }
        }
    }
    let state = if rows.is_empty() && failures.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "collections": rows,
        "library_ids": used,
        "next_cursor": next,
        "state": state,
        "skipped_items": skipped,
        "partial_failures": failures,
        "auth_epoch": auth_epoch,
    }))
}

/// `media.collection.items` — payload
/// `{media_ref, cursor?, limit?}`; `media_ref.item_id` is the collection id.
pub(crate) fn collection_items(
    routes: &Routes,
    media: &MediaRef,
    auth_epoch: u64,
    cursor: Option<&str>,
    limit: Option<i32>,
) -> Result<Value, ApiError> {
    media.validate()?;
    let id = media_id(media)?;
    let size = page_limit(limit)?;
    let offset = parse_offset(cursor)?;
    let path = format!("/library/collections/{id}/items");
    let response = routes.get(&path, &container_parameters(offset, size))?;
    let (raw, next) = page_rows(&response, offset, size)?;
    let (items, skipped) = collection_entries(raw, id, &media.source_id, &media.principal_id, offset);
    let state = if items.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "collection_id": media.item_id,
        "items": items,
        "next_cursor": next.map(|end| format!("pms:{end}")),
        "state": state,
        "skipped_items": skipped,
        "partial_failures": [],
        "auth_epoch": auth_epoch,
    }))
}

/// `media.playlists.list` — payload
/// `{source_id, principal_id, cursor?, limit?}`.
///
/// Non-video playlists stay in provider order as `disabled` rows: hiding them
/// would make the library look shorter than the server says it is.
pub(crate) fn playlists(
    routes: &Routes,
    source_id: &str,
    principal_id: &str,
    auth_epoch: u64,
    cursor: Option<&str>,
    limit: Option<i32>,
) -> Result<Value, ApiError> {
    let size = page_limit(limit)?;
    let offset = parse_offset(cursor)?;
    let response = routes.get("/playlists", &container_parameters(offset, size))?;
    let (raw, next) = page_rows(&response, offset, size)?;
    let mut items = Vec::with_capacity(raw.len());
    let mut skipped = 0usize;
    for row in raw {
        match playlist_row(row, source_id, principal_id) {
            Some(item) => items.push(item),
            None => skipped += 1,
        }
    }
    let state = if items.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "playlists": items,
        "next_cursor": next.map(|end| format!("pms:{end}")),
        "state": state,
        "skipped_items": skipped,
        "partial_failures": [],
        "auth_epoch": auth_epoch,
    }))
}

/// `media.playlist.items` — payload `{media_ref, cursor?, limit?}`.
///
/// The queue item id (`playlistItemID`) is reported next to the media id so a
/// play queue entry is never mistaken for a library item.
pub(crate) fn playlist_items(
    routes: &Routes,
    media: &MediaRef,
    auth_epoch: u64,
    cursor: Option<&str>,
    limit: Option<i32>,
) -> Result<Value, ApiError> {
    media.validate()?;
    let id = media_id(media)?;
    let size = page_limit(limit)?;
    let offset = parse_offset(cursor)?;
    let path = format!("/playlists/{id}/items");
    let response = routes.get(&path, &container_parameters(offset, size))?;
    let (raw, next) = page_rows(&response, offset, size)?;
    let (items, skipped) = playlist_entries(raw, &media.source_id, &media.principal_id, offset);
    let state = if items.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "playlist_id": media.item_id,
        "items": items,
        "next_cursor": next.map(|end| format!("pms:{end}")),
        "state": state,
        "skipped_items": skipped,
        "partial_failures": [],
        "auth_epoch": auth_epoch,
    }))
}

/// `media.extras.list` — payload `{media_ref}`.
///
/// Each extra is its own metadata item: it keeps its own `MediaRef`, so
/// playing it runs in its own session and cannot move the main title's resume
/// point. Nothing here starts a scan or asks the server to generate extras.
pub(crate) fn extras(
    routes: &Routes,
    media: &MediaRef,
    auth_epoch: u64,
) -> Result<Value, ApiError> {
    media.validate()?;
    let id = media_id(media)?;
    let path = format!("/library/metadata/{id}/extras");
    let response = routes.get(&path, &[])?;
    let container = container(&response).map_err(provider_error)?;
    let raw = rows(container, "Metadata").map_err(provider_error)?;
    let mut extras = Vec::with_capacity(raw.len().min(MAX_EXTRAS));
    let mut skipped = 0usize;
    let mut overflow = 0usize;
    for row in raw {
        if extras.len() == MAX_EXTRAS {
            overflow += 1;
            continue;
        }
        match extra_row(row, &media.source_id, &media.principal_id) {
            Some(item) => extras.push(item),
            None => skipped += 1,
        }
    }
    let state = if extras.is_empty() { "empty" } else { "ok" };
    Ok(json!({
        "main_media_ref": media,
        "extras": extras,
        "state": state,
        "next_cursor": Value::Null,
        "truncated": overflow > 0,
        "skipped_items": skipped,
        "overflow_items": overflow,
        "auth_epoch": auth_epoch,
    }))
}

fn hub_rows(
    response: &Value,
    source: &str,
    principal: &str,
    cap: usize,
) -> Result<Vec<Value>, ApiError> {
    let container = container(response).map_err(provider_error)?;
    let hubs = rows(container, "Hub").map_err(provider_error)?;
    Ok(hubs
        .iter()
        .enumerate()
        .map(|(index, hub)| hub_row(hub, index, source, principal, cap))
        .collect())
}

fn hub_row(hub: &Value, index: usize, source: &str, principal: &str, cap: usize) -> Value {
    let identity = field_text(hub, "hubIdentifier", 128).or_else(|| field_text(hub, "context", 128));
    let hub_type = hub["type"].as_str().unwrap_or_default();
    let supported = matches!(
        hub_type,
        "movie" | "show" | "season" | "episode" | "clip" | "trailer" | "video" | "mixed"
    );
    let mut state = "ok";
    let mut reason: Option<&'static str> = None;
    let mut items: Vec<Value> = Vec::new();
    let mut skipped = 0usize;
    let mut overflow = 0usize;
    if !supported {
        state = "disabled";
        reason = Some("UNSUPPORTED_HUB_TYPE");
    } else {
        match hub.get("Metadata") {
            Some(Value::Array(entries)) => {
                for entry in entries {
                    if items.len() == cap {
                        overflow += 1;
                        continue;
                    }
                    match media_entry(entry, source, principal) {
                        Some(item) => items.push(item),
                        None => skipped += 1,
                    }
                }
                if items.is_empty() {
                    state = "empty";
                }
            }
            None | Some(Value::Null) => state = "empty",
            Some(_) => {
                state = "failed";
                reason = Some("PROVIDER_RESPONSE_INVALID");
            }
        }
    }
    json!({
        "row_id": identity.clone().unwrap_or_else(|| format!("row:{index}")),
        "stable_id": identity.is_some(),
        "title": field_text(hub, "title", MAX_TEXT),
        "type": field_text(hub, "type", 32),
        "style": field_text(hub, "style", 32),
        "more": hub["more"].as_bool().unwrap_or(false),
        "position": index + 1,
        "state": state,
        "reason_code": reason,
        "items": items,
        "skipped_items": skipped,
        "truncated": overflow > 0,
        "overflow_items": overflow,
    })
}


fn sections(routes: &Routes) -> Result<Vec<String>, ApiError> {
    let response = routes.get("/library/sections", &[])?;
    let container = container(&response).map_err(provider_error)?;
    let mut sections = Vec::new();
    for directory in rows(container, "Directory").map_err(provider_error)? {
        if !matches!(directory["type"].as_str(), Some("movie") | Some("show")) {
            continue;
        }
        let Some(id) = identifier(&directory["key"]) else { continue };
        if safe_provider_id(&id).is_none() {
            continue;
        }
        sections.push(id);
        if sections.len() == MAX_SECTIONS {
            break;
        }
    }
    Ok(sections)
}

fn collection_page(
    routes: &Routes,
    section: &str,
    offset: i64,
    size: i32,
    source: &str,
    principal: &str,
) -> Result<(Vec<Value>, Option<i64>, usize), ApiError> {
    let path = format!("/library/sections/{section}/collections");
    let response = routes.get(&path, &container_parameters(offset, size))?;
    let (raw, next) = page_rows(&response, offset, size)?;
    let (items, skipped) = collection_entries(raw, section, source, principal, offset);
    Ok((items, next, skipped))
}

fn collection_entries(
    raw: &[Value],
    section: &str,
    source: &str,
    principal: &str,
    offset: i64,
) -> (Vec<Value>, usize) {
    let mut items = Vec::with_capacity(raw.len());
    let mut skipped = 0usize;
    for (index, row) in raw.iter().enumerate() {
        match collection_row(row, section, source, principal) {
            Some(mut item) => {
                item["position"] = json!(offset + index as i64 + 1);
                items.push(item);
            }
            None => skipped += 1,
        }
    }
    (items, skipped)
}

fn collection_row(row: &Value, section: &str, source: &str, principal: &str) -> Option<Value> {
    let item_id = provider_item_id(row)?;
    Some(json!({
        "media_ref": media_ref(source, principal, &item_id),
        "library_id": section,
        "title": field_text(row, "title", MAX_TEXT),
        "subtype": collection_subtype(row),
        "child_count": number(&row["childCount"]).and_then(|value| u32::try_from(value).ok()),
        // 合集没有自定义海报时，Plex 仍可能给 art；至少让卡片有图可显示。
        "poster_path": image(row, "thumb").or_else(|| image(row, "art")),
        "backdrop_path": image(row, "art"),
        "added_at_ms": seconds_ms(&row["addedAt"]),
        "updated_at_ms": seconds_ms(&row["updatedAt"]),
        "state": "ok",
        "reason_code": Value::Null,
    }))
}

fn collection_subtype(row: &Value) -> Option<&'static str> {
    match row["subtype"].as_str()? {
        "movie" => Some("movie"),
        "show" => Some("show"),
        _ => None,
    }
}

fn playlist_row(row: &Value, source: &str, principal: &str) -> Option<Value> {
    let item_id = provider_item_id(row)?;
    let playlist_type = row["playlistType"].as_str().unwrap_or_default();
    let supported = playlist_type == "video";
    let known_type = match playlist_type {
        "video" => Some("video"),
        "audio" => Some("audio"),
        "photo" => Some("photo"),
        _ => None,
    };
    Some(json!({
        "media_ref": media_ref(source, principal, &item_id),
        "title": field_text(row, "title", MAX_TEXT),
        "playlist_type": known_type,
        "smart": row["smart"].as_bool().unwrap_or(false),
        "item_count": number(&row["leafCount"]).and_then(|value| u32::try_from(value).ok()),
        "duration_ms": number(&row["duration"]).filter(|value| *value <= EXACT_JSON_MAX),
        "poster_path": image(row, "composite"),
        "added_at_ms": seconds_ms(&row["addedAt"]),
        "updated_at_ms": seconds_ms(&row["updatedAt"]),
        "last_viewed_at_ms": seconds_ms(&row["lastViewedAt"]),
        "state": if supported { "ok" } else { "disabled" },
        "reason_code": if supported { Value::Null } else { json!("UNSUPPORTED_PLAYLIST_TYPE") },
        "detail": if supported { Value::Null } else { json!("Only video playlists are in round-one scope") },
    }))
}

fn playlist_entries(
    raw: &[Value],
    source: &str,
    principal: &str,
    offset: i64,
) -> (Vec<Value>, usize) {
    let mut items = Vec::with_capacity(raw.len());
    let mut skipped = 0usize;
    for (index, row) in raw.iter().enumerate() {
        match media_entry(row, source, principal) {
            Some(mut item) => {
                item["position"] = json!(offset + index as i64 + 1);
                item["queue_item_id"] = json!(
                    identifier(&row["playlistItemID"])
                        .filter(|value| safe_provider_id(value).is_some())
                );
                items.push(item);
            }
            None => skipped += 1,
        }
    }
    (items, skipped)
}

fn media_entry(row: &Value, source: &str, principal: &str) -> Option<Value> {
    let item_id = provider_item_id(row)?;
    Some(json!({
        "media_ref": media_ref(source, principal, &item_id),
        "title": field_text(row, "title", MAX_TEXT),
        "kind": kind(row),
        "year": number(&row["year"]).and_then(|value| i32::try_from(value).ok()).filter(|value| *value > 0),
        "overview": field_text(row, "summary", MAX_LONG_TEXT),
        "poster_path": image(row, "thumb"),
        "backdrop_path": image(row, "art"),
        "parent_id": identifier(&row["parentRatingKey"]).filter(|value| safe_provider_id(value).is_some()),
        "parent_title": field_text(row, "parentTitle", MAX_TEXT),
        "grandparent_title": field_text(row, "grandparentTitle", MAX_TEXT),
        "season_number": number(&row["parentIndex"]).and_then(|value| u32::try_from(value).ok()),
        "episode_number": number(&row["index"]).and_then(|value| u32::try_from(value).ok()),
        "rating": row["rating"].as_f64().filter(|rating| (0.0..=10.0).contains(rating)),
        "release_date": field_text(row, "originallyAvailableAt", 32),
        "progress": progress(row),
        "duration_ms": number(&row["duration"]).filter(|value| *value <= EXACT_JSON_MAX),
    }))
}

fn extra_row(row: &Value, source: &str, principal: &str) -> Option<Value> {
    let mut item = media_entry(row, source, principal)?;
    item["extra_type"] = json!(extra_type(row));
    Some(item)
}

fn extra_type(row: &Value) -> Option<&'static str> {
    let raw = row["subtype"].as_str().or_else(|| row["type"].as_str())?;
    Some(match raw {
        "trailer" => "trailer",
        "deletedScene" => "deleted_scene",
        "interview" => "interview",
        "musicVideo" => "music_video",
        "behindTheScenes" => "behind_the_scenes",
        "sceneOrSample" => "scene_or_sample",
        "liveMusicVideo" => "live_music_video",
        "lyricMusicVideo" => "lyric_music_video",
        "concert" => "concert",
        "featurette" => "featurette",
        "short" => "short",
        "other" => "other",
        _ => return None,
    })
}

fn media_ref(source: &str, principal: &str, item: &str) -> Value {
    json!({"source_id": source, "principal_id": principal, "item_id": item})
}

fn kind(row: &Value) -> MediaKind {
    match row["type"].as_str() {
        Some("show") => MediaKind::Series,
        Some("clip") | Some("trailer") => MediaKind::Video,
        Some(value) => MediaKind::from_raw(value),
        None => MediaKind::Unknown,
    }
}

fn progress(row: &Value) -> Option<f64> {
    match (number(&row["viewOffset"]), number(&row["duration"])) {
        (Some(position), Some(length)) if length > 0 => {
            Some((position as f64 / length as f64).clamp(0.0, 1.0))
        }
        _ => None,
    }
}

fn seconds_ms(value: &Value) -> Option<u64> {
    number(value)
        .and_then(|seconds| seconds.checked_mul(1000))
        .filter(|ms| *ms <= EXACT_JSON_MAX)
}

fn field_text(row: &Value, field: &str, max: usize) -> Option<String> {
    bounded(row.get(field)?.as_str()?, max)
}

fn bounded(value: &str, max: usize) -> Option<String> {
    let cleaned: String = value
        .chars()
        .filter(|character| !character.is_control() || matches!(*character, '\n' | '\t'))
        .take(max)
        .collect();
    let cleaned = cleaned.trim();
    (!cleaned.is_empty()).then(|| cleaned.to_owned())
}

fn image(row: &Value, field: &str) -> Option<String> {
    let path = field_text(row, field, MAX_PATH)?;
    let mut path = path.trim();
    // 反代/自定义域名有时把 thumb 写成绝对 URL；核心的图片接口只吃 Plex 路径。
    for prefix in ["https://", "http://"] {
        if let Some(rest) = path.strip_prefix(prefix) {
            if let Some(slash) = rest.find('/') {
                path = &rest[slash..];
            }
            break;
        }
    }
    (path.starts_with('/') && !path.starts_with("//") && !path.contains(['\\', ':']))
        .then(|| path.to_owned())
}

fn safe_provider_id(id: &str) -> Option<&str> {
    path_id(id).ok()
}

fn provider_item_id(row: &Value) -> Option<String> {
    let id = identifier(&row["ratingKey"])?;
    if safe_provider_id(&id).is_none() {
        return None;
    }
    Some(id)
}

fn media_id<'a>(media: &'a MediaRef) -> Result<&'a str, ApiError> {
    safe_provider_id(&media.item_id).ok_or_else(|| ApiError::invalid("payload.media_ref.item_id"))
}

fn page_limit(limit: Option<i32>) -> Result<i32, ApiError> {
    let limit = limit.unwrap_or(DEFAULT_LIMIT);
    if (1..=MAX_LIMIT).contains(&limit) {
        Ok(limit)
    } else {
        Err(ApiError::invalid("payload.limit"))
    }
}

fn parse_offset(cursor: Option<&str>) -> Result<i64, ApiError> {
    match cursor {
        None => Ok(0),
        Some(value) => {
            let text = value
                .strip_prefix("pms:")
                .ok_or_else(|| ApiError::invalid("payload.cursor"))?;
            text.parse::<i64>()
                .ok()
                .filter(|offset| (1..=MAX_OFFSET).contains(offset) && text == offset.to_string())
                .ok_or_else(|| ApiError::invalid("payload.cursor"))
        }
    }
}

fn container_parameters(offset: i64, size: i32) -> [(&'static str, String); 2] {
    [
        ("X-Plex-Container-Start", offset.to_string()),
        ("X-Plex-Container-Size", size.to_string()),
    ]
}

fn page_rows(response: &Value, offset: i64, size: i32) -> Result<(&[Value], Option<i64>), ApiError> {
    let container = container(response).map_err(provider_error)?;
    let raw = rows(container, "Metadata").map_err(provider_error)?;
    if !raw.is_empty() && number(&container["offset"]).is_some_and(|actual| actual != offset as u64) {
        return Err(ApiError::new(
            "PROVIDER_RESPONSE_INVALID",
            "Plex returned a page for a different offset",
        ));
    }
    if raw.len() > size as usize {
        return Err(ApiError::new(
            "PROVIDER_RESPONSE_INVALID",
            "Plex returned more items than requested",
        ));
    }
    let end = offset + raw.len() as i64;
    let total = number(&container["totalSize"]).and_then(|value| i64::try_from(value).ok());
    let next = (!raw.is_empty() && total.is_none_or(|total| end < total)).then_some(end);
    Ok((raw, next))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Mutex};
    use std::thread;
    use std::time::{Duration, Instant};

    use crate::sources::plex::discovery;

    const MACHINE: &str = "server";
    const TOKEN: &str = "TEST_TOKEN";

    #[derive(Clone, Debug)]
    struct Recorded {
        method: String,
        target: String,
        token: Option<String>,
    }

    /// Loopback PMS that answers the route probe and a fixed set of documented
    /// read-only paths, recording every request the module sends.
    struct Fixture {
        addr: String,
        log: Arc<Mutex<Vec<Recorded>>>,
        delays: Arc<Mutex<HashMap<String, Duration>>>,
        stop: Arc<AtomicBool>,
        join: Option<thread::JoinHandle<()>>,
    }

    impl Fixture {
        fn start(entries: Vec<(&'static str, u16, Value)>) -> Self {
            let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
            listener.set_nonblocking(true).unwrap();
            let addr = format!("http://{}", listener.local_addr().unwrap());
            let log = Arc::new(Mutex::new(Vec::new()));
            let delays: Arc<Mutex<HashMap<String, Duration>>> = Arc::new(Mutex::new(HashMap::new()));
            let stop = Arc::new(AtomicBool::new(false));
            let server_log = Arc::clone(&log);
            let server_delays = Arc::clone(&delays);
            let server_stop = Arc::clone(&stop);
            let join = thread::spawn(move || {
                while !server_stop.load(Ordering::Relaxed) {
                    let (stream, _) = match listener.accept() {
                        Ok(pair) => pair,
                        Err(_) => {
                            thread::sleep(Duration::from_millis(2));
                            continue;
                        }
                    };
                    stream.set_nonblocking(false).unwrap();
                    stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
                    let mut reader = BufReader::new(&stream);
                    let mut request = String::new();
                    if reader.read_line(&mut request).is_err() {
                        continue;
                    }
                    let mut token = None;
                    loop {
                        let mut header = String::new();
                        match reader.read_line(&mut header) {
                            Ok(0) | Err(_) => break,
                            Ok(_) if header == "\r\n" => break,
                            Ok(_) => {}
                        }
                        if let Some((name, value)) = header.split_once(':') {
                            if name.trim().eq_ignore_ascii_case("x-plex-token") {
                                token = Some(value.trim().to_owned());
                            }
                        }
                    }
                    let mut parts = request.split_ascii_whitespace();
                    let method = parts.next().unwrap_or_default().to_owned();
                    let target = parts.next().unwrap_or_default().to_owned();
                    server_log.lock().unwrap().push(Recorded { method, target: target.clone(), token });
                    let path = target.split('?').next().unwrap_or("/");
                    let (status, body) = entries
                        .iter()
                        .find(|(route, _, _)| *route == path)
                        .map(|(_, status, body)| (*status, body.clone()))
                        .unwrap_or((404, json!({"error": "unexpected fixture route"})));
                    // 延迟注入：请求已记录在案，按路径挂起一段时间再回包。
                    // 单线程循环意味着延迟期间不接新连接——测试里请保持短延迟。
                    if let Some(delay) = server_delays.lock().unwrap().get(path).copied() {
                        thread::sleep(delay);
                    }
                    let body = body.to_string();
                    let status = match status {
                        200 => "200 OK",
                        404 => "404 Not Found",
                        _ => "500 Internal Server Error",
                    };
                    let mut out = &stream;
                    let _ = write!(
                        out,
                        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                }
            });
            Self { addr, log, delays, stop, join: Some(join) }
        }

        /// 让 path 的响应挂起 duration 再回（毫秒级延迟注入），用来验证客户端
        /// 的超时 / 慢响应处理。同一 path 再次调用会覆盖；传 `Duration::ZERO`
        /// 等于取消延迟。延迟在请求记录之后生效，`recorded()` 仍看得到慢请求。
        fn delay(&self, path: &str, duration: Duration) {
            self.delays.lock().unwrap().insert(path.to_owned(), duration);
        }

        fn recorded(&self) -> Vec<Recorded> {
            self.log.lock().unwrap().clone()
        }

        fn paths(&self) -> Vec<String> {
            self.recorded()
                .into_iter()
                .map(|request| request.target.split('?').next().unwrap_or("/").to_owned())
                .collect()
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            self.stop.store(true, Ordering::Relaxed);
            if let Some(join) = self.join.take() {
                let _ = join.join();
            }
        }
    }

    fn identity() -> Vec<(&'static str, u16, Value)> {
        let identity = json!({"MediaContainer": {"machineIdentifier": MACHINE}});
        vec![("/identity", 200, identity.clone()), ("/", 200, identity)]
    }

    fn routes_for(fixture: &Fixture) -> Routes {
        let resource = json!([{
            "clientIdentifier": MACHINE, "name": "Fixture", "provides": "server",
            "accessToken": TOKEN, "connections": [{"uri": fixture.addr, "local": true}]
        }])
        .to_string();
        let mut servers = discovery::parse(resource.as_bytes()).ok().unwrap().servers;
        let server = servers.remove(MACHINE).unwrap();
        let routes =
            Routes::new(server.machine_id, "fixture".into(), TOKEN, server.routes, false).ok().unwrap();
        routes.set_policy(None, false, true, &[], false, || Ok(())).ok().unwrap();
        routes
    }

    fn media_ref(item: &str) -> MediaRef {
        MediaRef { source_id: "source-a".into(), principal_id: "principal-a".into(), item_id: item.into() }
    }

    /// The whole surface is documented GET traffic and the resource token never
    /// leaves an authenticated request.
    fn assert_contract(fixture: &Fixture) {
        for request in fixture.recorded() {
            assert_eq!(request.method, "GET", "read-only surface sent {}", request.target);
            let lower = request.target.to_ascii_lowercase();
            for forbidden in ["delete", "scan", "refresh", "match", "edit", "admin", "actions"] {
                assert!(!lower.contains(forbidden), "unexpected mutation target {}", request.target);
            }
            let path = request.target.split('?').next().unwrap_or("/");
            if path == "/identity" {
                assert!(request.token.is_none(), "/identity must not receive the resource token");
            } else {
                assert_eq!(
                    request.token.as_deref(),
                    Some(TOKEN),
                    "{} must be authenticated",
                    request.target
                );
            }
        }
    }

    #[test]
    fn hubs_keep_provider_order_and_label_rows_the_account_cannot_use() {
        let mut entries = identity();
        entries.push((
            "/hubs",
            200,
            json!({"MediaContainer": {"Hub": [
                {"hubIdentifier": "home.recentlyAdded", "type": "movie", "title": "Recently Added", "Metadata": [
                    {"ratingKey": "10", "type": "movie", "title": "First", "key": "/library/metadata/10",
                     "thumb": "/library/metadata/10/thumb/1"},
                    {"ratingKey": "11", "type": "movie", "title": "Second"}
                ]},
                {"hubIdentifier": "home.continue", "type": "episode", "Metadata": "not-an-array"},
                {"type": "music", "title": "Music"},
                {"hubIdentifier": "home.empty", "type": "movie", "Metadata": []},
                {"hubIdentifier": "home.capped", "type": "movie", "Metadata": [
                    {"ratingKey": "20"}, {"ratingKey": "21"}, {"ratingKey": "22"}
                ]}
            ]}}),
        ));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);
        let result = hubs(&routes, "source-a", "principal-a", 7, Some(2)).ok().unwrap();

        assert_eq!(result["state"], "ok");
        assert_eq!(result["auth_epoch"], 7);
        assert!(result["next_cursor"].is_null());
        let rows = result["hubs"].as_array().unwrap();
        assert_eq!(rows.len(), 5);
        assert_eq!(rows[0]["row_id"], "home.recentlyAdded");
        assert_eq!(rows[0]["stable_id"], true);
        assert_eq!(rows[0]["position"], 1);
        assert_eq!(rows[0]["state"], "ok");
        assert_eq!(rows[0]["items"].as_array().unwrap().len(), 2);
        assert_eq!(rows[0]["items"][0]["media_ref"]["source_id"], "source-a");
        assert_eq!(rows[0]["items"][0]["media_ref"]["principal_id"], "principal-a");
        assert_eq!(rows[0]["items"][0]["poster_path"], "/library/metadata/10/thumb/1");
        assert!(rows[0]["items"][0].get("key").is_none());
        assert!(
            !result.to_string().contains("/library/metadata/10\""),
            "provider key leaked into the row"
        );

        assert_eq!(rows[1]["state"], "failed");
        assert_eq!(rows[1]["reason_code"], "PROVIDER_RESPONSE_INVALID");
        assert_eq!(rows[1]["position"], 2);
        assert_eq!(rows[2]["state"], "disabled");
        assert_eq!(rows[2]["reason_code"], "UNSUPPORTED_HUB_TYPE");
        assert_eq!(rows[2]["row_id"], "row:2");
        assert_eq!(rows[2]["stable_id"], false);
        assert_eq!(rows[3]["state"], "empty");
        assert_eq!(rows[4]["state"], "ok");
        assert_eq!(rows[4]["truncated"], true);
        assert_eq!(rows[4]["overflow_items"], 1);
        assert_eq!(rows[4]["items"].as_array().unwrap().len(), 2);

        assert!(fixture.recorded().iter().any(|request| request.target == "/hubs?count=2"));
        assert_contract(&fixture);
    }

    #[test]
    fn hub_items_bound_the_page_and_reject_an_empty_hub_identifier() {
        let mut entries = identity();
        entries.push((
            "/hubs/items",
            200,
            json!({"MediaContainer": {"more": true, "Metadata": [
                {"ratingKey": "31", "type": "movie", "title": "One"},
                {"type": "movie", "title": "No identity"},
                {"ratingKey": "32", "type": "movie", "title": "Two"},
                {"ratingKey": "33", "type": "movie", "title": "Three"}
            ]}}),
        ));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);
        let result =
            hub_items(&routes, "source-a", "principal-a", 9, "home.recentlyAdded", Some(2))
                .ok()
                .unwrap();
        assert_eq!(result["hub_id"], "home.recentlyAdded");
        assert_eq!(result["items"].as_array().unwrap().len(), 2);
        assert_eq!(result["truncated"], true);
        assert_eq!(result["overflow_items"], 1);
        assert_eq!(result["skipped_items"], 1);
        assert_eq!(result["more"], true);
        assert!(result["next_cursor"].is_null());

        let before = fixture.recorded().len();
        let error = hub_items(&routes, "source-a", "principal-a", 9, "   ", Some(2)).err().unwrap();
        assert_eq!(error.code, "INVALID_ARGUMENT");
        assert_eq!(fixture.recorded().len(), before, "an invalid hub id must not reach the server");

        let target = fixture
            .recorded()
            .into_iter()
            .find(|request| request.target.starts_with("/hubs/items?"))
            .unwrap()
            .target;
        assert!(target.contains("identifier=home.recentlyAdded"), "{target}");
        assert!(target.contains("count=2"), "{target}");
        assert_contract(&fixture);
    }

    #[test]
    fn collections_stay_per_section_and_isolate_a_failing_section() {
        let mut entries = identity();
        entries.push((
            "/library/sections",
            200,
            json!({"MediaContainer": {"Directory": [
                {"key": "2", "type": "movie", "title": "Movies"},
                {"key": "3", "type": "show", "title": "Shows"},
                {"key": "4", "type": "artist", "title": "Music"},
                {"type": "movie", "title": "No key"}
            ]}}),
        ));
        entries.push((
            "/library/sections/2/collections",
            200,
            json!({"MediaContainer": {
                "offset": 0, "totalSize": 3, "Metadata": [
                    {"ratingKey": "100", "title": "Trilogy", "subtype": "collection"},
                    {"title": "No identity"},
                    {"ratingKey": "101", "title": "Duology", "subtype": "collection"}
                ]}}),
        ));
        entries.push(("/library/sections/3/collections", 500, Value::Null));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);

        let result =
            collections(&routes, "source-a", "principal-a", 11, None, None, Some(50)).ok().unwrap();
        // `library_ids` lists the sections this page actually read; the
        // failing section is reported with its reason in `partial_failures`.
        assert_eq!(result["library_ids"], json!(["2"]));
        assert_eq!(result["state"], "ok");
        assert_eq!(result["skipped_items"], 1);
        assert!(result["next_cursor"].is_null());
        let rows = result["collections"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["media_ref"]["item_id"], "100");
        assert_eq!(rows[0]["library_id"], "2");
        assert_eq!(rows[0]["position"], 1);
        assert_eq!(rows[1]["media_ref"]["item_id"], "101");
        assert_eq!(rows[1]["position"], 3);
        let failures = result["partial_failures"].as_array().unwrap();
        assert_eq!(failures.len(), 1);
        assert_eq!(failures[0]["library_id"], "3");
        assert_eq!(failures[0]["error"]["code"], "ROUTE_UNREACHABLE");

        let targets = fixture.paths();
        assert!(targets.contains(&"/library/sections/2/collections".to_owned()));
        assert!(targets.contains(&"/library/sections/3/collections".to_owned()));
        assert!(!targets.contains(&"/library/sections/4/collections".to_owned()));
        assert_contract(&fixture);
    }

    #[test]
    fn collections_report_empty_when_the_account_has_no_video_sections() {
        let mut entries = identity();
        entries.push(("/library/sections", 200, json!({"MediaContainer": {"Directory": []}})));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);
        let result = collections(&routes, "source-a", "principal-a", 11, None, None, None).ok().unwrap();
        assert_eq!(result["state"], "empty");
        assert!(result["collections"].as_array().unwrap().is_empty());
        assert!(result["library_ids"].as_array().unwrap().is_empty());
        assert!(result["partial_failures"].as_array().unwrap().is_empty());
        assert_eq!(fixture.paths(), ["/identity", "/", "/library/sections"]);
        assert_contract(&fixture);
    }

    #[test]
    fn collection_items_page_with_the_pms_cursor() {
        let mut entries = identity();
        entries.push((
            "/library/collections/9/items",
            200,
            json!({"MediaContainer": {
                "offset": 0, "totalSize": 3, "Metadata": [
                    {"ratingKey": "41", "type": "movie", "title": "First"},
                    {"ratingKey": "42", "type": "movie", "title": "Second"}
                ]}}),
        ));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);
        let result = collection_items(&routes, &media_ref("9"), 3, None, Some(50)).ok().unwrap();
        assert_eq!(result["collection_id"], "9");
        assert_eq!(result["items"].as_array().unwrap().len(), 2);
        assert_eq!(result["items"][0]["position"], 1);
        assert_eq!(result["items"][1]["position"], 2);
        assert_eq!(result["next_cursor"], "pms:2");
        assert!(result["partial_failures"].as_array().unwrap().is_empty());
        let target = fixture
            .recorded()
            .into_iter()
            .find(|request| request.target.starts_with("/library/collections/9/items?"))
            .unwrap()
            .target;
        assert!(target.contains("X-Plex-Container-Start=0"), "{target}");
        assert!(target.contains("X-Plex-Container-Size=50"), "{target}");
        assert_contract(&fixture);
    }

    #[test]
    fn collection_items_advance_and_reject_a_page_for_another_offset() {
        let mut entries = identity();
        entries.push((
            "/library/collections/9/items",
            200,
            json!({"MediaContainer": {
                "offset": 2, "totalSize": 3, "Metadata": [
                    {"ratingKey": "43", "type": "movie", "title": "Third"}
                ]}}),
        ));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);
        let result =
            collection_items(&routes, &media_ref("9"), 3, Some("pms:2"), Some(50)).ok().unwrap();
        assert_eq!(result["items"].as_array().unwrap().len(), 1);
        assert_eq!(result["items"][0]["position"], 3);
        assert!(result["next_cursor"].is_null());
        let target = fixture
            .recorded()
            .into_iter()
            .find(|request| request.target.starts_with("/library/collections/9/items?"))
            .unwrap()
            .target;
        assert!(target.contains("X-Plex-Container-Start=2"), "{target}");
        assert_contract(&fixture);

        for cursor in ["2", "pms:0", "pms:-1", "pms:2x"] {
            let before = fixture.recorded().len();
            let error =
                collection_items(&routes, &media_ref("9"), 3, Some(cursor), None).err().unwrap();
            assert_eq!(error.code, "INVALID_ARGUMENT", "cursor {cursor} must be rejected locally");
            assert_eq!(fixture.recorded().len(), before);
        }

        let mut mismatched = identity();
        mismatched.push((
            "/library/collections/9/items",
            200,
            json!({"MediaContainer": {
                "offset": 0, "totalSize": 3, "Metadata": [
                    {"ratingKey": "41", "type": "movie", "title": "First"}
                ]}}),
        ));
        let fixture = Fixture::start(mismatched);
        let routes = routes_for(&fixture);
        let error = collection_items(&routes, &media_ref("9"), 3, Some("pms:2"), None).err().unwrap();
        assert_eq!(error.code, "PROVIDER_RESPONSE_INVALID");
    }

    #[test]
    fn playlists_keep_non_video_rows_disabled_and_queue_items_distinct() {
        let mut entries = identity();
        entries.push((
            "/playlists",
            200,
            json!({"MediaContainer": {
                "offset": 0, "totalSize": 6, "Metadata": [
                    {"ratingKey": "7", "title": "Watch order", "playlistType": "video", "leafCount": 2},
                    {"ratingKey": "8", "title": "Album", "playlistType": "audio"},
                    {"ratingKey": "9", "title": "Photos", "playlistType": "photo"},
                    {"title": "No identity"}
                ]}}),
        ));
        entries.push((
            "/playlists/7/items",
            200,
            json!({"MediaContainer": {
                "offset": 0, "totalSize": 2, "Metadata": [
                    {"ratingKey": "42", "type": "movie", "title": "Shared title", "playlistItemID": 1001},
                    {"ratingKey": "42", "type": "movie", "title": "Shared title", "playlistItemID": 1002}
                ]}}),
        ));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);

        let listed = playlists(&routes, "source-a", "principal-a", 4, None, Some(50)).ok().unwrap();
        assert_eq!(listed["state"], "ok");
        assert_eq!(listed["skipped_items"], 1);
        assert_eq!(listed["next_cursor"], "pms:4");
        let rows = listed["playlists"].as_array().unwrap();
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0]["state"], "ok");
        assert_eq!(rows[0]["playlist_type"], "video");
        assert_eq!(rows[0]["item_count"], 2);
        assert_eq!(rows[1]["state"], "disabled");
        assert_eq!(rows[1]["reason_code"], "UNSUPPORTED_PLAYLIST_TYPE");
        assert_eq!(rows[1]["playlist_type"], "audio");
        assert_eq!(rows[2]["state"], "disabled");
        assert_eq!(rows[2]["playlist_type"], "photo");

        let items = playlist_items(&routes, &media_ref("7"), 4, None, None).ok().unwrap();
        assert_eq!(items["playlist_id"], "7");
        let queue = items["items"].as_array().unwrap();
        assert_eq!(queue.len(), 2);
        assert_eq!(queue[0]["position"], 1);
        assert_eq!(queue[1]["position"], 2);
        assert_eq!(queue[0]["media_ref"]["item_id"], queue[1]["media_ref"]["item_id"]);
        assert_eq!(queue[0]["queue_item_id"], "1001");
        assert_eq!(queue[1]["queue_item_id"], "1002");
        assert_ne!(queue[0]["queue_item_id"], queue[1]["queue_item_id"]);
        assert_contract(&fixture);
    }

    #[test]
    fn extras_are_independent_media_refs_and_an_empty_title_stays_empty() {
        let mut entries = identity();
        entries.push((
            "/library/metadata/101/extras",
            200,
            json!({"MediaContainer": {"Metadata": [
                {"ratingKey": "301", "type": "clip", "subtype": "trailer", "title": "Trailer"},
                {"ratingKey": "302", "type": "clip", "subtype": "deletedScene", "title": "Cut scene"},
                {"type": "clip", "title": "No identity"}
            ]}}),
        ));
        entries.push((
            "/library/metadata/102/extras",
            200,
            json!({"MediaContainer": {"Metadata": []}}),
        ));
        let fixture = Fixture::start(entries);
        let routes = routes_for(&fixture);

        let result = extras(&routes, &media_ref("101"), 5).ok().unwrap();
        assert_eq!(result["main_media_ref"]["item_id"], "101");
        assert_eq!(result["state"], "ok");
        assert_eq!(result["skipped_items"], 1);
        assert_eq!(result["truncated"], false);
        let rows = result["extras"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0]["extra_type"], "trailer");
        assert_eq!(rows[1]["extra_type"], "deleted_scene");
        assert_eq!(rows[0]["media_ref"]["item_id"], "301");
        assert_eq!(rows[1]["media_ref"]["item_id"], "302");
        for row in rows {
            assert_ne!(row["media_ref"]["item_id"], "101");
            assert_eq!(row["media_ref"]["source_id"], "source-a");
            assert_eq!(row["media_ref"]["principal_id"], "principal-a");
        }

        let empty = extras(&routes, &media_ref("102"), 5).ok().unwrap();
        assert_eq!(empty["state"], "empty");
        assert!(empty["extras"].as_array().unwrap().is_empty());
        assert_contract(&fixture);
    }

    #[test]
    fn delay_holds_a_response_and_stays_within_the_read_only_contract() {
        let mut entries = identity();
        entries.push(("/hubs", 200, json!({"MediaContainer": {"Hub": []}})));
        let fixture = Fixture::start(entries);
        fixture.delay("/hubs", Duration::from_millis(300));
        let routes = routes_for(&fixture);
        let started = Instant::now();
        hubs(&routes, "source-a", "principal-a", 1, None).ok().unwrap();
        // 延迟注入确实挂起了响应：探测路径（/identity、/）不带延迟，
        // 所以总耗时至少是注入的挂起时长（留一点调度余量）。
        assert!(started.elapsed() >= Duration::from_millis(250), "delay was not applied");
        assert_contract(&fixture);
    }
}
