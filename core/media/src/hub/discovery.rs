use super::*;
use crate::models::SearchMeta;
use serde::Deserialize;
use serde_json::Value;
use std::collections::{BTreeMap, HashSet};
use std::hash::{Hash, Hasher};
use base64::Engine;

fn file_label(raw: &str) -> Option<String> {
    let (_, encoded) = raw.strip_prefix("f:")?.split_once(':')?;
    String::from_utf8(base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(encoded).ok()?).ok()
}

pub(super) fn episode_coordinates(item: &MediaItem) -> Option<(i32,i32)> {
    let (season,episode) = (item.season_number?,item.episode_number?);
    (item.kind==MediaKind::Episode && season>=0 && episode>0).then_some((season,episode))
}

#[derive(Deserialize)]
struct Scope {
    query: String,
    sources: Vec<String>,
    libraries: Vec<String>,
    offset: usize,
    limit: usize,
    #[serde(default)]
    filters: BTreeMap<String, Value>,
    #[serde(default)]
    sort: Option<String>,
    #[serde(default)]
    descending: bool,
    #[serde(default)]
    cursor: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Discovery {
    items: Vec<MediaItem>,
    total: usize,
    more: bool,
    errors: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    next_cursor: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    meta: Option<SearchMeta>,
}

#[derive(Default)]
struct ScopedPage {
    rows: Vec<MediaItem>,
    more: bool,
    next_cursor: Option<String>,
    meta: Option<SearchMeta>,
}

#[derive(Serialize, Deserialize)]
struct CursorState {
    version: u8,
    key: u64,
    page: usize,
    #[serde(default)]
    cursor: Option<String>,
}

const CURSOR_VERSION: u8 = 1;
const MAX_CURSOR_PAGE: usize = 1_000_000;
const MAX_HUB_CURSOR_BYTES: usize = 8192;
const MAX_HUB_CURSOR_DECODED: usize = 4096;

fn invalid_cursor() -> MediaError {
    MediaError::Other("搜索游标无效或已过期".into())
}

fn hash_json<H: Hasher>(value: &Value, state: &mut H) {
    std::mem::discriminant(value).hash(state);
    match value {
        Value::Null => {}
        Value::Bool(value) => value.hash(state),
        Value::Number(value) => value.to_string().hash(state),
        Value::String(value) => value.hash(state),
        Value::Array(values) => {
            values.len().hash(state);
            for value in values { hash_json(value, state); }
        }
        Value::Object(values) => {
            values.len().hash(state);
            let mut entries: Vec<_> = values.iter().collect();
            entries.sort_by(|a, b| a.0.cmp(b.0));
            for (key, value) in entries {
                key.hash(state);
                hash_json(value, state);
            }
        }
    }
}

fn cursor_key(scope: &Scope, source: &str, library: &str) -> u64 {
    let mut state = std::collections::hash_map::DefaultHasher::new();
    b"dvplayer-discover-cursor-v1".hash(&mut state);
    scope.query.trim().hash(&mut state);
    scope.sources.hash(&mut state);
    scope.libraries.hash(&mut state);
    scope.limit.hash(&mut state);
    scope.sort.hash(&mut state);
    scope.descending.hash(&mut state);
    scope.filters.len().hash(&mut state);
    for (key, value) in &scope.filters {
        key.hash(&mut state);
        hash_json(value, &mut state);
    }
    source.hash(&mut state);
    library.hash(&mut state);
    state.finish()
}

fn encode_cursor(state: &CursorState) -> Result<String> {
    let bytes = serde_json::to_vec(state).map_err(|_| MediaError::Other("搜索游标编码失败".into()))?;
    Ok(base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes))
}

fn decode_cursor(raw: &str, key: u64) -> Result<CursorState> {
    if raw.is_empty() || raw.len() > MAX_HUB_CURSOR_BYTES { return Err(invalid_cursor()); }
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(raw).map_err(|_| invalid_cursor())?;
    if bytes.len() > MAX_HUB_CURSOR_DECODED { return Err(invalid_cursor()); }
    let state: CursorState = serde_json::from_slice(&bytes).map_err(|_| invalid_cursor())?;
    if state.version != CURSOR_VERSION || state.key != key || state.page > MAX_CURSOR_PAGE ||
        state.cursor.as_deref().is_some_and(|cursor| cursor.is_empty() || cursor.len() > crate::custom::protocol::MAX_CURSOR_BYTES) {
        return Err(invalid_cursor());
    }
    Ok(state)
}

impl Entry {
    pub(super) fn cloud(&self) -> bool {
        matches!(self.source.kind(), "p115" | "quark")
    }

    // 用户选的是来源与库的并集。空的交集绝不能作为“不限范围”传给驱动。
    fn scoped(&self, hub: &MediaHub, scope: &Scope, page: usize, cursor: Option<&CursorState>) -> Result<ScopedPage> {
        let all = (scope.sources.is_empty() && scope.libraries.is_empty()) || scope.sources.contains(&self.id);
        let query = scope.query.trim();
        if self.cloud() {
            let mut ids = Vec::new();
            if !all {
                ids = scope.libraries.iter().filter_map(|s| s.strip_prefix("catalog:")?.parse::<i64>().ok()).filter(|n| *n > 0).collect();
                if ids.is_empty() { return Ok(ScopedPage::default()); }
            }
            let rows = self.source.indexed_items(query, &ids, page * scope.limit, scope.limit)?;
            return Ok(ScopedPage { more: rows.len() >= scope.limit, rows, ..Default::default() });
        }
        if all && !query.is_empty() {
            let mut hits = hub.search_entry(self,query)?;
            let start = page * scope.limit;
            let more = hits.len() > start + scope.limit;
            hits.truncate(start + scope.limit);
            return Ok(ScopedPage { rows: hits.into_iter().skip(start).collect(), more, ..Default::default() });
        }
        let libraries = if all {
            self.source.libraries()?.into_iter().map(|l| l.id).collect::<Vec<_>>()
        } else {
            scope.libraries.iter().filter_map(|id| split(id).ok()).filter(|(src, _)| *src == self.id).map(|(_, id)| id.to_owned()).collect()
        };
        let single_library = libraries.len() == 1;
        let mut result = ScopedPage::default();
        let mut options = ListQuery {
            filters: scope.filters.clone(),
            sort: scope.sort.clone(),
            descending: scope.descending,
            ..Default::default()
        };
        options.cursor = cursor.and_then(|state| state.cursor.clone());
        for lib in libraries {
            let number = (page + 1) as i32;
            let count = scope.limit as i32;
            let batch = if query.is_empty() {
                self.source.items(&lib, number, count, &options)?
            } else {
                self.source.search_library(&lib, query, number, count, &options)?
            };
            result.more |= batch.has_more() || batch.next_cursor.is_some();
            if single_library {
                result.next_cursor = batch.next_cursor;
                result.meta = batch.meta;
                result.rows = batch.items;
            } else {
                result.rows.extend(batch.items);
            }
        }
        Ok(result)
    }
}

impl MediaHub {
    fn cursor_target(&self, scope: &Scope) -> Result<Option<(String, u64)>> {
        if scope.libraries.len() != 1 || !scope.sources.is_empty() {
            if scope.cursor.is_some() {
                return Err(MediaError::Other("游标只支持单个非网盘媒体库".into()));
            }
            return Ok(None);
        }
        let qualified = &scope.libraries[0];
        let (source, library) = match split(qualified) {
            Ok(parts) => parts,
            Err(_) if scope.cursor.is_some() => return Err(invalid_cursor()),
            Err(_) => return Ok(None),
        };
        let Some(entry) = self.entries.iter().find(|entry| entry.id.as_str() == source) else {
            if scope.cursor.is_some() { return Err(invalid_cursor()); }
            return Ok(None);
        };
        if entry.cloud() {
            if scope.cursor.is_some() {
                return Err(MediaError::Other("游标只支持单个非网盘媒体库".into()));
            }
            return Ok(None);
        }
        Ok(Some((entry.id.clone(), cursor_key(scope, source, library))))
    }

    pub(crate) fn discover(&self, payload: &str) -> Result<Discovery> {
        let scope: Scope = serde_json::from_str(payload).map_err(|_| MediaError::Other("搜索范围无效".into()))?;
        if !(1..=200).contains(&scope.limit) || scope.offset > MAX_CURSOR_PAGE || scope.query.len() > 1024 ||
            scope.libraries.len() > 256 || scope.filters.len() > 64 || scope.sort.as_ref().map_or(false, |sort| sort.len() > 64) {
            return Err(MediaError::Other("搜索范围或分页超出限制".into()));
        }
        let target = self.cursor_target(&scope)?;
        let state = match (&target, scope.cursor.as_deref()) {
            (Some((_, key)), Some(raw)) => Some(decode_cursor(raw, *key)?),
            (None, Some(_)) => return Err(MediaError::Other("游标只支持单个非网盘媒体库".into())),
            _ => None,
        };
        if state.is_some() && scope.offset != 0 { return Err(invalid_cursor()); }
        let page = state.as_ref().map(|state| state.page).unwrap_or(scope.offset / scope.limit);
        let scope_ref = &scope;
        let mut groups: Vec<Group> = Vec::new();
        let mut errors = Vec::new();
        let mut more = false;
        let mut seen = HashSet::new();
        let mut next_state = None;
        let mut meta = None;
        // 最多 COLLECT_CONCURRENCY 个源同时问，但不再按块等齐：慢源只占住
        // 自己那个槽位，空出来的槽位立刻跑后面的源（和 `MediaHub::search` 同口径）。
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        let results: Vec<_> = std::thread::scope(|threads| {
            let handles: Vec<_> = self.entries.iter().map(|entry| {
                let gate = &gate;
                let cursor = match (&target, &state) {
                    (Some((source, _)), Some(state)) if source == &entry.id => Some(state),
                    _ => None,
                };
                threads.spawn(move || {
                    let _permit = gate.enter();
                    entry.scoped(self, scope_ref, page, cursor)
                })
            }).collect();
            handles.into_iter().map(|h| h.join()).collect::<Vec<_>>()
        });
        for (entry, result) in self.entries.iter().zip(results) {
            let Ok(Ok(ScopedPage { mut rows, more: has_next, next_cursor, meta: source_meta })) = result else {
                errors.push(format!("{}：暂时无法读取，请重试", entry.source.name()));
                continue;
            };
            more |= has_next;
            if entry.offline && !rows.is_empty() {
                errors.push(format!("{}：正在显示本机索引，联网后可播放", entry.source.name()));
            }
            if let Some((_, key)) = target.as_ref().filter(|(source, _)| source == &entry.id) {
                meta = source_meta;
                if has_next && !rows.is_empty() && page < MAX_CURSOR_PAGE {
                    next_state = Some(CursorState {
                        version: CURSOR_VERSION,
                        key: *key,
                        page: page + 1,
                        cursor: next_cursor,
                    });
                }
            }
            let priority = self.entries.iter().position(|e| e.id == entry.id).unwrap();
            for item in &mut rows { promote_episode(item); }
            qualify_items(&entry.id, &mut rows);
            for item in rows {
                if !seen.insert(item.id.clone()) { continue; }
                let key = GroupKey::of(&item);
                let candidate = Candidate { item, priority, source_id: entry.id.clone(), source_name: entry.source.name().into() };
                if let Some(group) = groups.iter_mut().find_map(|g| g.key.absorb(&key).then_some(g)) {
                    group.push(candidate);
                } else {
                    groups.push(Group::new(key, candidate));
                }
            }
        }
        for source in &scope.sources {
            if !self.entries.iter().any(|e| &e.id == source) { errors.push("部分来源未连接".into()); break; }
        }
        for g in &mut groups { g.sort(); }
        let items: Vec<_> = groups.into_iter().map(Group::finish).collect();
        let next_cursor = next_state.map(|state| encode_cursor(&state)).transpose()?;
        Ok(Discovery { total: items.len(), items, more, errors, next_cursor, meta })
    }

    pub(crate) fn current_versions(&self, id: &str) -> Result<Vec<ItemSource>> {
        let (entry,raw)=self.route(id)?;
        let detail=self.detail(id)?;
        let progress=if detail.is_watched==Some(true) {1.0} else {0.0};
        if matches!(detail.kind,MediaKind::Movie|MediaKind::Episode) && !entry.offline {
            let versions=self.version_rows(entry,raw,progress)?;
            if !versions.is_empty() { return Ok(versions); }
        }
        Ok(vec![ItemSource {item_id:id.into(),source_id:entry.id.clone(),source_name:entry.source.name().into(),
            label:if entry.offline {Some("离线，请重新连接".into())} else {file_label(raw)},
            progress,available:!entry.offline,resolution:detail.resolution}])
    }

    pub(super) fn discover_versions(&self, id: &str) -> Result<Vec<ItemSource>> {
        let (own, raw) = self.route(id)?;
        let detail = self.detail(id)?;
        if detail.kind == MediaKind::Episode {
            let versions = self.version_rows(own, raw, 0.0)?;
            return Ok(self.episode_versions(id, &detail, versions));
        }
        if detail.kind == MediaKind::Season { return Ok(Vec::new()); }
        let mut key = GroupKey::new(id, detail.kind, &detail.tmdb_id, &detail.imdb_id,
            detail.release_date.as_deref().and_then(crate::text::year_of), detail.episode_count);
        let mut candidates = vec![ItemSource {
            item_id: id.into(), source_id: own.id.clone(), source_name: own.source.name().into(),
            resolution: detail.resolution, progress: if detail.is_watched == Some(true) { 1.0 } else { 0.0 },
            available: true, label: if own.cloud() { file_label(raw) } else { None },
        }];
        if key.tmdb.is_some() || key.imdb.is_some() {
            // 云盘不走标题搜索：异名影片也能依靠本地索引反查，纠错后立即生效。
            if let Some(tmdb) = key.tmdb {
                for entry in self.entries.iter().filter(|e| e.cloud()) {
                    let Ok(mut hits) = entry.source.indexed_items(&format!("tmdb:{tmdb}"), &[], 0, 200) else { continue; };
                    qualify_items(&entry.id, &mut hits);
                    for mut hit in hits {
                        promote_episode(&mut hit);
                        if !key.absorb(&GroupKey::of(&hit)) { continue; }
                        let label = file_label(split(&hit.id)?.1);
                        candidates.push(ItemSource { item_id: hit.id, source_id: entry.id.clone(),
                            source_name: entry.source.name().into(), resolution: hit.resolution,
                            label, available: true, progress: hit.progress });
                    }
                }
            }
            if self.entries.len() > 1 && !detail.title.trim().is_empty() {
                if let Ok(found) = self.search(&detail.title) {
                    for group in found.items {
                        if !key.absorb(&GroupKey::of(&group)) { continue; }
                        for row in group.sources {
                            if row.item_id == id { candidates[0].progress = candidates[0].progress.max(row.progress); }
                            else { candidates.push(row); }
                        }
                    }
                }
            }
        }
        if candidates[0].progress == 0.0 && own.source.kind() == "fnos" {
            candidates[0].progress = live_progress(own.source.as_ref(), raw).unwrap_or(0.0);
        }
        let mut seen = HashSet::new();
        // 候选源的版本探测互不依赖：Movie 先拿好每个候选的行，再并发查
        // PlaybackInfo（最多 COLLECT_CONCURRENCY 路），输出顺序仍按候选顺序。
        let mut pending: Vec<(ItemSource, Option<(&Entry, String)>)> = Vec::new();
        for mut row in candidates {
            if !seen.insert(row.item_id.clone()) { continue; }
            let (entry, raw) = self.route(&row.item_id)?;
            let raw = raw.to_string();
            if entry.cloud() && row.label.is_none() { row.label = file_label(&raw); }
            if entry.offline {
                row.available = false;
                row.label = Some("离线，请重新连接".into());
            }
            let lookup = (detail.kind == MediaKind::Movie && !entry.offline)
                .then_some((entry, raw));
            pending.push((row, lookup));
        }
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        let lookups: Vec<Option<Result<Vec<ItemSource>>>> = std::thread::scope(|scope| {
            let handles: Vec<_> = pending
                .iter()
                .map(|(row, lookup)| {
                    let gate = &gate;
                    lookup.as_ref().map(|(entry, raw)| {
                        let progress = row.progress;
                        scope.spawn(move || {
                            let _permit = gate.enter();
                            self.version_rows(entry, raw, progress)
                        })
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|handle| {
                    handle.map(|handle| {
                        handle
                            .join()
                            .unwrap_or_else(|_| Err(MediaError::Other("版本查询内部错误".into())))
                    })
                })
                .collect()
        });
        let mut rows = Vec::new();
        for ((mut row, _), lookup) in pending.into_iter().zip(lookups) {
            if let Some(lookup) = lookup {
                match lookup {
                    Ok(versions) if !versions.is_empty() => { rows.extend(versions); continue; }
                    Err(_) => { row.available = false; row.label = Some("无法读取版本，请重试".into()); }
                    _ => {}
                }
            }
            rows.push(row);
        }
        Ok(rows)
    }

    // 只有明确父剧和完整季集坐标才允许跨源；S00 是有效的特别篇，未知季绝不补 1。
    fn episode_versions(&self, id: &str, detail: &MediaDetail, mut rows: Vec<ItemSource>) -> Vec<ItemSource> {
        let Some(mut parent) = detail.parent_id.clone() else { return rows; };
        let Ok(mut series) = self.detail(&parent) else { return rows; };
        if series.kind == MediaKind::Season {
            let Some(show) = series.parent_id else { return rows; };
            parent = show;
            let Ok(show) = self.detail(&parent) else { return rows; };
            series = show;
        }
        if series.kind != MediaKind::Series { return rows; }
        let query = ListQuery { kinds: vec!["episode".into()], recursive: true, sort: Some("episode".into()), ..Default::default() };
        let mut coords = None;
        for page in 1..=8 {
            let Ok(batch) = self.children(&parent,page,200,&query) else { return rows; };
            if let Some(target) = batch.items.iter().find(|v| v.id == id) {
                coords = episode_coordinates(target);
                break;
            }
            if !batch.has_more() { break; }
        }
        let Some(coords) = coords else { return rows; };
        let Ok(shows) = self.discover_versions(&parent) else { return rows; };
        let mut seen = HashSet::from([id.to_owned()]);
        if rows.is_empty() {
            if let Ok((own,raw)) = self.route(id) {
                rows.push(ItemSource { item_id:id.to_owned(),source_id:own.id.clone(),
                    source_name:own.source.name().into(),label:file_label(raw),resolution:detail.resolution.clone(),
                    progress:if detail.is_watched==Some(true) {1.0} else {0.0},available:!own.offline });
            }
        }
        let shows: Vec<_> = shows
            .into_iter()
            .filter(|s| s.available && s.item_id != parent)
            .take(32)
            .collect();
        // 各候选剧集互不依赖：并行翻页找同季同集号（最多 COLLECT_CONCURRENCY
        // 路），结果按剧集原顺序合并；以前逐剧串行，每部再逐页串行。
        let gate = crate::ffi::Gate::new(COLLECT_CONCURRENCY);
        let looked_up: Vec<Vec<(String, std::result::Result<Vec<ItemSource>, ItemSource>)>> =
            std::thread::scope(|scope| {
                let handles: Vec<_> = shows
                    .iter()
                    .map(|show| {
                        let gate = &gate;
                        let query = &query;
                        scope.spawn(move || {
                            let _permit = gate.enter();
                            let mut matches = Vec::new();
                            for page in 1..=8 {
                                let Ok(batch) = self.children(&show.item_id, page, 200, query) else {
                                    break;
                                };
                                let more = batch.has_more();
                                let mut matched = false;
                                for item in batch.items {
                                    if episode_coordinates(&item) != Some(coords) { continue; }
                                    matched = true;
                                    let matched_id = item.id.clone();
                                    let route_id = item.id.clone();
                                    let Ok((entry, raw)) = self.route(&route_id) else { continue; };
                                    let label = file_label(raw);
                                    let outcome = match self.version_rows(entry, raw, item.progress) {
                                        Ok(extra) if extra.is_empty() => Ok(vec![ItemSource {
                                            source_id: entry.id.clone(),
                                            source_name: entry.source.name().into(), label,
                                            item_id: item.id, progress: item.progress,
                                            resolution: item.resolution, available: !entry.offline,
                                        }]),
                                        Ok(extra) => Ok(extra),
                                        Err(_) => Err(ItemSource {
                                            source_id: entry.id.clone(),
                                            source_name: entry.source.name().into(),
                                            label: Some("暂时无法读取此集版本".into()),
                                            item_id: item.id, progress: item.progress,
                                            resolution: item.resolution, available: false,
                                        }),
                                    };
                                    matches.push((matched_id, outcome));
                                }
                                if matched || !more { break; }
                            }
                            matches
                        })
                    })
                    .collect();
                handles
                    .into_iter()
                    .map(|handle| handle.join().unwrap_or_default())
                    .collect()
            });
        for matched in looked_up {
            for (matched_id, outcome) in matched {
                if !seen.insert(matched_id) { continue; }
                match outcome {
                    Ok(extra) => rows.extend(extra),
                    Err(row) => rows.push(row),
                }
            }
        }
        rows
    }

    fn version_rows(&self, entry: &Entry, raw: &str, progress: f64) -> Result<Vec<ItemSource>> {
        let mut versions = entry.source.versions(raw)?;
        let single = versions.len() == 1;
        for version in &mut versions {
            version.item_id = qualify(&entry.id, &version.item_id);
            version.source_id.clone_from(&entry.id);
            version.available &= !entry.offline;
            version.source_name = entry.source.name().into();
            if single { version.progress = version.progress.max(progress); }
        }
        Ok(versions)
    }
}
