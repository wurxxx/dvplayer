use super::*;

fn item_count(obj: &Map<String, Value>) -> Option<i64> {
    obj.get("itemCount")?.as_i64().filter(|n| *n >= 0)
}

// 以各组首次出现的位置保留源的相关性排序；没有分组的条目仍各占一个位置。
fn order_seasons(items: &mut [MediaItem]) {
    if !items.iter().any(|item| item.group_key.is_some()) {
        return;
    }
    let mut groups = std::collections::HashMap::new();
    for (index, item) in items.iter().enumerate() {
        if let Some(key) = &item.group_key {
            groups.entry(key.clone()).or_insert(index);
        }
    }
    let mut positions = std::collections::HashMap::new();
    for (index, item) in items.iter().enumerate() {
        if item.group_key.is_none() {
            positions.insert(item.id.clone(), index);
        }
    }
    items.sort_by_key(|item| match &item.group_key {
        Some(key) => (groups[key], item.season_number.unwrap_or(i32::MAX)),
        None => (positions[&item.id], 0),
    });
}

impl DvPlayerAdapter {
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
                item_count: item_count(obj),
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
                    item_count: section.item_count,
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
                item_count: None,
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
            order_seasons(&mut mapped);
            out.push(HomeSection {
                item_count: item_count(obj),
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
            total: section.item_count.unwrap_or(-1),
            meta: None,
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
    pub(super) fn query_filters(&self, query: &ListQuery) -> Map<String, Value> {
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

    pub(super) fn parse_paged(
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
        let meta = if self.definition.schema == protocol::SCHEMA_V2 {
            value.get("meta").map(|v| serde_json::from_value(v.clone())).transpose()?
        } else {
            None
        };
        Ok(Paged {
            items,
            total,
            page,
            page_size,
            meta,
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
        order_seasons(&mut items);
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
            group_key: obj.get("groupKey").and_then(Value::as_str).filter(|s| !s.is_empty()).map(str::to_owned),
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
            next_item_id: obj.get("nextItemId")
                .and_then(|v| encode_ref_id(v, self.definition.schema))
                .filter(|next| next != item_id),
            season_number: obj.get("seasonNumber").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()),
            episode_number: obj.get("episodeNumber").and_then(Value::as_i64).and_then(|n| i32::try_from(n).ok()),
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
