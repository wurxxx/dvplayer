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
    assert_eq!(first.total, -1);
    assert!(first.has_more());
    let second = home_only
        .items(&libraries[0].id, 2, 2, &ListQuery::default())
        .unwrap();
    assert_eq!(second.items.len(), 1);
    assert_eq!(second.items[0].title, "首页条目 3");
    assert_eq!(second.total, -1);
    assert!(!second.has_more());
    let beyond = home_only
        .items(&libraries[0].id, 3, 2, &ListQuery::default())
        .unwrap();
    assert!(beyond.items.is_empty());
    assert_eq!(beyond.total, -1);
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
fn twenty_encrypted_images_hit_disk_without_entering_js_again() {
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;

    let _guard = RUNTIME_TEST_LOCK.lock().unwrap_or_else(|p| p.into_inner());
    let mut adapter = v2_adapter(r#"
let calls = 0;
dvplayer.registerSource({
  schema: 2, revision: 1, id: "image.test", name: "Images", version: "1",
  features: ["home", "play", "image"],
  permissions: { domains: [], mediaDomains: [], imageDomains: ["127.0.0.1"], http: true, capabilities: ["http", "crypto"] },
  async home() { return { sections: [] }; },
  async play() { return { sources: [] }; },
  async image(env, req) {
    if (req.url.endsWith("/calls")) return { url: req.url + "/" + calls };
    if (++calls > 20) return { url: req.url };
    const zero = "00000000000000000000000000000000";
    return { url: req.url, decode: { algorithm: "aes-cbc", key: zero, iv: zero, padding: "pkcs7" } };
  }
});
"#).allow_loopback_for_tests();
    let dir = tempfile::tempdir().unwrap();
    adapter.data_dir = dir.path().to_str().unwrap().into();
    adapter.manifest.asset_id = "asset-a".into();
    adapter.state.lock().unwrap().allow_http_confirmed = true;

    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let origin = format!("http://{}", listener.local_addr().unwrap());
    listener.set_nonblocking(true).unwrap();
    let server = std::thread::spawn(move || {
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        for index in 0..20u8 {
            let mut stream = loop {
                match listener.accept() {
                    Ok((stream, _)) => break stream,
                    Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                        assert!(std::time::Instant::now() < deadline);
                        std::thread::sleep(Duration::from_millis(1));
                    }
                    Err(err) => panic!("{err}"),
                }
            };
            stream.set_nonblocking(false).unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            for line in BufReader::new(&stream).lines() {
                if line.unwrap().is_empty() {
                    break;
                }
            }
            let body = crate::custom::crypto::aes(
                false, "cbc", &[0; 16], &[0; 16], &[0xff, 0xd8, 0xff, index], "pkcs7",
            ).unwrap();
            write!(stream, "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", body.len()).unwrap();
            stream.write_all(&body).unwrap();
        }
    });
    let mut files = Vec::new();
    for index in 0..20u8 {
        let image = adapter.image_source(&format!("{origin}/covers/../{index}")).unwrap();
        let path = url::Url::parse(&image.url).unwrap().to_file_path().unwrap();
        assert_eq!(std::fs::read(path).unwrap(), [0xff, 0xd8, 0xff, index]);
        files.push(image.url);
    }
    server.join().unwrap();
    let calls = |adapter: &DvPlayerAdapter| {
        adapter.call_protocol("image", json!({"url": format!("{origin}/calls")})).unwrap()["url"].clone()
    };
    assert_eq!(calls(&adapter), format!("{origin}/calls/20"));
    for (index, file) in files.iter().enumerate() {
        assert_eq!(&adapter.image_source(&format!("{origin}/{index}")).unwrap().url, file);
    }
    assert_eq!(calls(&adapter), format!("{origin}/calls/20"));

    let first = format!("{origin}/0");
    adapter.state.lock().unwrap().allow_http_confirmed = false;
    assert!(adapter.image_source(&first).is_err());
    adapter.state.lock().unwrap().allow_http_confirmed = true;
    adapter.manifest.asset_id = "asset-b".into();
    assert_eq!(adapter.image_source(&first).unwrap().url, first);
    assert_eq!(calls(&adapter), format!("{origin}/calls/21"));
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
