#![cfg(test)]

use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use base64::Engine as _;
use serde_json::{json, Value};

use crate::custom::api;
use crate::custom::codec;
use crate::custom::crypto::{self, FormatCode};
use crate::custom::source::{self, CustomSource};
use crate::custom::store::{self, AssetManifest, InstanceState, TvBoxLiveSummary};
use crate::custom::tvbox;
use crate::models::ListQuery;
use crate::sources::{MediaSource, SourceConfig};

static LOOPBACK_LOCK: Mutex<()> = Mutex::new(());

struct LoopbackGuard {
    _guard: std::sync::MutexGuard<'static, ()>,
}

impl LoopbackGuard {
    fn enter() -> Self {
        let guard = LOOPBACK_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        source::TEST_LOOPBACK.store(true, Ordering::SeqCst);
        api::API_TEST_LOOPBACK.store(true, Ordering::SeqCst);
        Self { _guard: guard }
    }
}

impl Drop for LoopbackGuard {
    fn drop(&mut self) {
        source::TEST_LOOPBACK.store(false, Ordering::SeqCst);
        api::API_TEST_LOOPBACK.store(false, Ordering::SeqCst);
    }
}

type Handler = Arc<dyn Fn(&str, &str, &BTreeMap<String, String>) -> (u16, Vec<(String, String)>, Vec<u8>) + Send + Sync>;

struct TestServer {
    addr: SocketAddr,
    stop: Arc<AtomicBool>,
    handle: Option<std::thread::JoinHandle<()>>,
}

impl TestServer {
    fn start(handler: Handler) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let addr = listener.local_addr().unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let stop_thread = stop.clone();
        let handle = std::thread::spawn(move || loop {
            if stop_thread.load(Ordering::SeqCst) {
                break;
            }
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
                    let mut buf = Vec::new();
                    let mut chunk = [0u8; 1024];
                    loop {
                        let n = match stream.read(&mut chunk) {
                            Ok(0) | Err(_) => break,
                            Ok(n) => n,
                        };
                        buf.extend_from_slice(&chunk[..n]);
                        if buf.windows(4).any(|w| w == b"\r\n\r\n") || buf.len() > 32 * 1024 {
                            break;
                        }
                    }
                    let head = String::from_utf8_lossy(&buf).to_string();
                    let mut lines = head.split("\r\n");
                    let first = lines.next().unwrap_or("").split_whitespace().collect::<Vec<_>>();
                    let method = first.first().copied().unwrap_or("GET").to_string();
                    let target = first.get(1).copied().unwrap_or("/").to_string();
                    let mut headers = BTreeMap::new();
                    for line in lines {
                        if let Some((name, value)) = line.split_once(':') {
                            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_string());
                        }
                    }
                    let (status, resp_headers, body) = handler(&method, &target, &headers);
                    let reason = match status {
                        200 => "OK",
                        206 => "Partial Content",
                        302 => "Found",
                        403 => "Forbidden",
                        404 => "Not Found",
                        _ => "Status",
                    };
                    let mut response = format!("HTTP/1.1 {status} {reason}\r\n").into_bytes();
                    for (name, value) in resp_headers {
                        response.extend_from_slice(format!("{name}: {value}\r\n").as_bytes());
                    }
                    response.extend_from_slice(format!("Content-Length: {}\r\nConnection: close\r\n\r\n", body.len()).as_bytes());
                    response.extend_from_slice(&body);
                    let _ = stream.write_all(&response);
                    let _ = stream.flush();
                }
                Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(10));
                }
                Err(_) => break,
            }
        });
        Self { addr, stop, handle: Some(handle) }
    }

    fn base(&self) -> String {
        format!("http://{}", self.addr)
    }
}

impl Drop for TestServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

fn http_get_raw(url: &str, extra_headers: &[(&str, &str)]) -> (u16, BTreeMap<String, String>, Vec<u8>) {
    let parsed = url::Url::parse(url).unwrap();
    let host = parsed.host_str().unwrap();
    let port = parsed.port().unwrap_or(80);
    let mut stream = TcpStream::connect((host, port)).unwrap();
    stream.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut request = format!("GET {} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\n", parsed.path());
    if let Some(query) = parsed.query() {
        request = format!("GET {}?{} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\n", parsed.path(), query);
    }
    for (name, value) in extra_headers {
        request.push_str(&format!("{name}: {value}\r\n"));
    }
    request.push_str("\r\n");
    stream.write_all(request.as_bytes()).unwrap();
    let mut raw = Vec::new();
    stream.read_to_end(&mut raw).unwrap();
    let split = raw.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
    let head = String::from_utf8_lossy(&raw[..split]).to_string();
    let mut lines = head.split("\r\n");
    let first = lines.next().unwrap_or("").split_whitespace().collect::<Vec<_>>();
    let status: u16 = first.get(1).and_then(|s| s.parse().ok()).unwrap_or(0);
    let mut headers = BTreeMap::new();
    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_string());
        }
    }
    (status, headers, raw[split + 4..].to_vec())
}

fn b64(bytes: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

fn asset_config(data_dir: &str, source_id: &str, asset_id: &str) -> SourceConfig {
    SourceConfig {
        id: source_id.to_string(),
        name: "测试源".into(),
        kind: "custom".into(),
        base: asset_id.to_string(),
        data_dir: data_dir.to_string(),
        ..SourceConfig::default()
    }
}

fn write_asset(data_dir: &str, source_id: &str, manifest: &AssetManifest, package: &[u8], state: &InstanceState) {
    let mut manifest = manifest.clone();
    if manifest.asset_id.is_empty() {
        manifest.asset_id = "cs-test".into();
    }
    manifest.fingerprint = store::sha256_hex(package);
    if manifest.format.is_empty() {
        manifest.format = "dvplayer".into();
    }
    manifest.display_name = if manifest.display_name.is_empty() { "测试源".into() } else { manifest.display_name.clone() };
    let dir = store::asset_dir(data_dir, &manifest.asset_id);
    store::ensure_private_dir(&dir).unwrap();
    store::write_atomic(&store::package_path(data_dir, &manifest.asset_id), package).unwrap();
    store::write_manifest(data_dir, &manifest).unwrap();
    store::save_state(data_dir, source_id, state).unwrap();
    store::bind_instance_asset(data_dir, source_id, &manifest.asset_id).unwrap();
}

#[test]
fn dom_prelude_supports_sample_selectors_and_mutations() {
    let script = r#"
(function () {
  const html = `<!doctype html><html><body>
    <ul class="content_playlist" id="list">
      <li class="row"><a class="vodlist_thumb" href="/detail/1.html" title="One" style="background-image:url('/p1.jpg')"><img data-src="/i1.jpg"><span class="pic_text">更新至2集</span></a><div class="info_right">剧</div></li>
      <li class="row"><a class="vodlist_thumb" href="/detail/2.html" title="Two"><span class="pic_text">电影</span></a><div class="info_right">电影</div></li>
    </ul>
    <div class="play_source_tab" id="NumTabv"><a>隐藏</a></div>
    <div class="play_source_tab"><a>线路一</a></div>
    <p id="lead">简介<div id="after">续行</div>
    <script>var player_aaaa={"id":"1","url":"/v.m3u8"};</script>
    <script src="/x.js"></script>
  </body></html>`;
  const $ = __dvHtml.load(html);
  if ($("ul.content_playlist a.vodlist_thumb[href]").length !== 2) throw new Error("selector length");
  const first = $("ul.content_playlist li.row").first();
  if (first.find("a.vodlist_thumb").attr("title") !== "One") throw new Error("first title");
  if ($("ul.content_playlist a.vodlist_thumb").eq(1).attr("title") !== "Two") throw new Error("eq");
  if ($('#lead > #after').length !== 0 || $('#lead').text().trim() !== "简介" || $('#after').length !== 1) throw new Error("p auto close");
  if ($("ul.content_playlist li.row").toArray().length !== 2) throw new Error("toArray");
  if (first.find("a").closest("a").attr("href") !== "/detail/1.html") throw new Error("closest");
  if (first.next().find("a").attr("title") !== "Two") throw new Error("next");
  if ($(".play_source_tab:not(#NumTabv) a").text() !== "线路一") throw new Error("not");
  const copy = first.clone(); copy.find(".pic_text").remove();
  if (copy.find(".pic_text").length !== 0 || first.find(".pic_text").length !== 1) throw new Error("clone/remove");
  if ($("script:not([src])").length !== 1) throw new Error("script not src");
  const m = /player_aaaa\s*=\s*(\{[\s\S]*\})\s*;?\s*$/.exec($("script:not([src])").text());
  if (!m || JSON.parse(m[1]).url !== "/v.m3u8") throw new Error("script text");
  if ($("script:not([src])").html().indexOf("player_aaaa") < 0) throw new Error("script html");
  if ($("body").text().indexOf("更新至2集") < 0) throw new Error("body text");
  if ($("ul.content_playlist a.vodlist_thumb[href]").filter(function (_, node) { return $(node).attr("title") === "Two"; }).length !== 1) throw new Error("filter");
  const arr = [];
  $("ul.content_playlist a.vodlist_thumb[href]").each(function (i, node) { arr.push($(node).attr("href")); });
  if (arr.join(",") !== "/detail/1.html,/detail/2.html") throw new Error("each");
  if ($("ul.content_playlist li.row").filter(function (_, node) { return $(node).text().indexOf("更新") >= 0; }).length !== 1) throw new Error("filter text");
  if (atob(btoa("abc")) !== "abc") throw new Error("atob");
  dvplayer.registerSource({schema:1,id:"dvplayer.test.dom",name:"DOM",version:"1",
    libraries:async()=>[],list:async()=>({items:[]}),detail:async()=>({}),play:async()=>({sources:[]})});
})();
"#;
    let registered = crate::custom::js::inspect_registration(script.as_bytes(), Duration::from_secs(5)).unwrap();
    assert_eq!(registered.kind, crate::custom::js::ScriptKind::DvPlayer);
    let definition = crate::custom::dvplayer::parse_definition(&registered.definition).unwrap();
    assert_eq!(definition.name, "DOM");
}

const UNIFIED_TEST_SCRIPT: &str = r#"
const SITE = "https://demo.example.com";
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.unified", name: "合成源", version: "1.0.1",
  publisher: "dvplayer", capabilities: ["http", "html"],
  settings: { fields: [
    { key: "site", label: "站点地址", type: "url", required: true, default: "https://demo.example.com/" }
  ] },
  async libraries() {
    return [
      { id: "featured", title: "推荐", category: "dvplayer" },
      { id: "1", title: "电影", category: "hidden" }
    ];
  },
  async list(env, req) {
    if (req.libraryId !== "featured" && req.libraryId !== "1") env.fail("NOT_FOUND", "该分类不存在");
    if (req.page === 1) {
      return { items: [{ id: "101", title: "示例电影", kind: "movie",
        posterPath: "https://img.example.com/a.jpg", backdropPath: "https://img.example.com/b.jpg",
        overview: "更新至2集", rating: 8, episodeCount: 2 }],
        page: 1, pageSize: req.pageSize, total: 2, hasMore: true };
    }
    if (req.page === 2) {
      return { items: [{ id: "102", title: "第二页影片", kind: "movie", posterPath: "https://img.example.com/a.jpg" }],
        page: 2, pageSize: req.pageSize, total: 2, hasMore: false };
    }
    env.fail("INVALID_RESPONSE", "分页已过期");
  },
  async search(env, req) {
    const query = String(req.query || "").trim();
    if (!query) return { items: [] };
    if (req.page === 1) {
      return { items: [{ id: "201", title: "搜索 " + query, kind: "movie", posterPath: "https://img.example.com/a.jpg" }],
        page: 1, pageSize: req.pageSize || 30, total: 2, hasMore: true };
    }
    if (req.page === 2) {
      return { items: [{ id: "202", title: "搜索第二页 " + query, kind: "movie" }],
        page: 2, pageSize: req.pageSize || 30, total: 2, hasMore: false };
    }
    env.fail("INVALID_RESPONSE", "搜索分页已过期");
  },
  async detail(env, req) {
    if (req.id === "lineA" || req.id === "lineB") {
      return { id: req.id, title: req.id === "lineA" ? "线路A" : "线路B", kind: "season",
        parentId: "101", posterPath: "https://img.example.com/a.jpg",
        episodeCount: req.id === "lineA" ? 2 : 1 };
    }
    if (req.id === "epA1" || req.id === "epA2" || req.id === "epB1") {
      const line = req.id === "epB1" ? "lineB" : "lineA";
      return { id: req.id, title: req.id === "epA2" ? "第2集" : "第1集", kind: "episode",
        parentId: line, posterPath: "https://img.example.com/a.jpg",
        episodeNumber: req.id === "epA2" ? 2 : 1, seriesTitle: "示例电影",
        parentTitle: line === "lineA" ? "线路A" : "线路B" };
    }
    if (req.id !== "101" && req.id !== "102") env.fail("NOT_FOUND", "影片不存在");
    return { id: req.id, title: "示例电影", kind: "series",
      posterPath: "https://img.example.com/a.jpg", backdropPath: "https://img.example.com/b.jpg",
      overview: "剧情简介", episodeCount: 2, playItemId: "epA1" };
  },
  async children(env, req) {
    if (req.parentId === "101") {
      return { items: [
        { id: "lineA", title: "线路A", kind: "season", parentId: "101", seasonNumber: 1, episodeCount: 2, posterPath: "https://img.example.com/a.jpg" },
        { id: "lineB", title: "线路B", kind: "season", parentId: "101", seasonNumber: 2, episodeCount: 1, posterPath: "https://img.example.com/a.jpg" }
      ], page: 1, pageSize: 30, total: 2, hasMore: false };
    }
    if (req.parentId === "lineA") {
      return { items: [
        { id: "epA1", title: "第1集", kind: "episode", parentId: "lineA", seasonNumber: 1, episodeNumber: 1, posterPath: "https://img.example.com/a.jpg" },
        { id: "epA2", title: "第2集", kind: "episode", parentId: "lineA", seasonNumber: 1, episodeNumber: 2, posterPath: "https://img.example.com/a.jpg" }
      ], page: req.page, pageSize: req.pageSize, total: 2, hasMore: false };
    }
    if (req.parentId === "lineB") {
      return { items: [
        { id: "epB1", title: "第1集", kind: "episode", parentId: "lineB", seasonNumber: 2, episodeNumber: 1, posterPath: "https://img.example.com/a.jpg" }
      ], page: req.page, pageSize: req.pageSize, total: 1, hasMore: false };
    }
    return { items: [] };
  },
  async play(env, req) {
    if (req.purpose === "download") env.fail("UNSUPPORTED", "仅支持在线播放");
    if (req.itemId === "epB1") env.fail("AUTH_REQUIRED", "该线路需要原站权限");
    if (req.itemId !== "epA1" && req.itemId !== "epA2") env.fail("NOT_FOUND", "选集无效");
    return { itemId: req.itemId, sources: [{ id: "main", name: "1080P 线路",
      url: "https://cdn.example.com/video.m3u8", mime: "application/vnd.apple.mpegurl",
      headers: { Referer: SITE + "/", Origin: SITE }, downloadable: false }] };
  }
});
"#;

/// v2 多线路源：play 永远返回两条线路，用来复现「按非默认线路播放」的
/// 记录删除路径（播放单元 ID 与带线路后缀的播放 ID 不一致）。
const MULTILINE_V2_SCRIPT: &str = r#"
dvplayer.registerSource({
  schema: 2, revision: 1, id: "dvplayer.test.multiline", name: "多线路测试源", version: "1.0.0",
  features: ["list", "search", "detail", "play"],
  permissions: {
    domains: [],
    mediaDomains: ["cdn.example.com"],
    imageDomains: [],
    capabilities: []
  },
  async list(env, req) {
    return { items: [{ id: "m1", title: "多线路影片", kind: "movie" }],
      page: 1, pageSize: req.pageSize || 30, total: 1, hasMore: false };
  },
  async search(env, req) { return { items: [] }; },
  async detail(env, req) {
    const value = req.id || req.itemId || req.ref;
    const id = value && typeof value === "object" ? String(value.id || "") : String(value || "");
    return { id: id || "m1", title: "多线路影片", kind: "movie" };
  },
  async play(env, req) {
    return { itemId: req.itemId, sources: [
      { id: "lineA", name: "线路A", url: "https://cdn.example.com/a.m3u8" },
      { id: "lineB", name: "线路B", url: "https://cdn.example.com/b.m3u8" }
    ] };
  }
});
"#;

#[test]
fn dvplayer_api_import_browse_search_detail_play_and_state() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let preview = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "合成源.js",
            "contentBase64": b64(UNIFIED_TEST_SCRIPT.as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(preview["format"], "dvplayer");
    assert_eq!(preview["displayName"], "合成源");
    assert_eq!(preview["canConfirm"], true);
    assert_eq!(preview["permissions"]["http"], false);
    let hosts = preview["permissions"]["domains"].as_array().unwrap();
    assert!(hosts.iter().any(|h| h == "demo.example.com"));
    assert!(hosts.iter().any(|h| h == "img.example.com"));
    assert!(hosts.iter().any(|h| h == "cdn.example.com"));
    let stage = preview["stagingId"].as_str().unwrap().to_string();

    let probed = api::call("probe", &json!({ "dataDir": data_dir, "stagingId": stage }).to_string(), None).unwrap();
    assert_eq!(probed["script"]["ok"], true);

    let confirmed = api::call(
        "confirm",
        &json!({
            "dataDir": data_dir,
            "stagingId": stage,
            "sourceId": "s1",
            "name": "合成源",
            "settings": { "site": "https://demo.example.com/" },
        })
        .to_string(),
        None,
    )
    .unwrap();
    let asset_id = confirmed["assetId"].as_str().unwrap().to_string();
    assert_eq!(confirmed["sourceConfig"]["base"], asset_id);
    assert_eq!(confirmed["sourceConfig"]["kind"], "custom");
    assert!(store::has_asset(&data_dir, &asset_id));
    // 普通配置里只出现本机引用；脚本内容与密钥不在配置里。
    let cfg_json = serde_json::to_string(&confirmed["sourceConfig"]).unwrap();
    assert!(!cfg_json.contains("registerSource"));

    let mut source = CustomSource::new(&asset_config(&data_dir, "s1", &asset_id));
    source.login().unwrap();
    assert_eq!(source.kind(), "custom");
    assert_eq!(source.name(), "合成源");

    let libraries = source.libraries().unwrap();
    assert_eq!(libraries.len(), 2);
    let featured = codec::encode("l", &["featured".into()]);
    assert_eq!(libraries[0].id, featured);
    assert_eq!(libraries[0].category, "dvplayer");
    assert_eq!(libraries[1].id, codec::encode("l", &["1".into()]));
    assert_eq!(libraries[1].category, "hidden");

    let query = ListQuery::default();
    let page1 = source.items(&featured, 1, 30, &query).unwrap();
    assert_eq!(page1.items.len(), 1);
    assert_eq!(page1.has_more(), true);
    assert_eq!(page1.total, 2);
    assert_eq!(page1.items[0].title, "示例电影");
    assert_eq!(page1.items[0].rating, Some(8.0));
    assert_eq!(page1.items[0].poster_path.as_deref(), Some("https://img.example.com/a.jpg"));

    let page2 = source.items(&featured, 2, 30, &query).unwrap();
    assert_eq!(page2.items.len(), 1);
    assert_eq!(page2.items[0].title, "第二页影片");
    assert_eq!(page2.has_more(), false);
    assert_eq!(page2.total, 2);
    assert!(source.items(&featured, 3, 30, &query).unwrap_err().to_string().contains("分页已过期"));

    let found = source.search("示例").unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].title, "搜索 示例");
    let paged_search = source.search_library(&featured, "示例", 1, 30, &query).unwrap();
    assert_eq!(paged_search.items.len(), 1);
    assert_eq!(paged_search.has_more(), true);
    let paged_search2 = source.search_library(&featured, "示例", 2, 30, &query).unwrap();
    assert_eq!(paged_search2.items[0].title, "搜索第二页 示例");
    assert_eq!(paged_search2.has_more(), false);

    let detail_id = codec::encode("i", &["101".into()]);
    let detail = source.detail(&detail_id).unwrap();
    assert_eq!(detail.title, "示例电影");
    assert_eq!(detail.kind, crate::models::MediaKind::Series);
    assert_eq!(detail.play_item_id.as_deref(), Some(codec::encode("i", &["epA1".into()]).as_str()));

    let seasons = source.children(&detail_id, 1, 30, &query).unwrap();
    assert_eq!(seasons.items.len(), 2);
    assert!(seasons.items.iter().all(|s| s.kind == crate::models::MediaKind::Season));
    let season1 = seasons.items[0].id.clone();
    let episodes = source.children(&season1, 1, 30, &query).unwrap();
    assert_eq!(episodes.items.len(), 2);
    assert_eq!(episodes.items[0].episode_number, Some(1));
    assert_eq!(episodes.items[0].kind, crate::models::MediaKind::Episode);
    let ep1 = episodes.items[0].id.clone();

    let season_detail = source.detail(&season1).unwrap();
    assert_eq!(season_detail.kind, crate::models::MediaKind::Season);
    assert_eq!(season_detail.parent_id.as_deref(), Some(detail_id.as_str()));
    let episode_detail = source.detail(&ep1).unwrap();
    assert_eq!(episode_detail.kind, crate::models::MediaKind::Episode);
    assert_eq!(episode_detail.parent_id.as_deref(), Some(season1.as_str()));

    let play = source.play_source(&ep1).unwrap();
    assert_eq!(play.url, "https://cdn.example.com/video.m3u8");
    assert_eq!(play.resolution.as_deref(), Some("1080P"));
    assert!(play.headers.iter().any(|h| h.name == "Referer" && h.value == "https://demo.example.com/"));
    assert!(play.headers.iter().any(|h| h.name == "Origin" && h.value == "https://demo.example.com"));

    // 原站权限拒绝保留错误，不绕过
    let ep_denied = seasons.items[1].id.clone();
    let episodes_line2 = source.children(&ep_denied, 1, 30, &query).unwrap();
    let err = source.play_source(&episodes_line2.items[0].id).unwrap_err();
    assert!(err.to_string().contains("原站权限"));

    let image = source.image_source("https://img.example.com/a.jpg").unwrap();
    assert_eq!(image.url, "https://img.example.com/a.jpg");
    assert!(image.headers.iter().any(|h| h.name == "User-Agent" && h.value.starts_with("DVPlayer/")));
    assert!(source.image_source("http://img.example.com/a.jpg").is_err());

    source.report_progress(&ep1, 30, 120).unwrap();
    let records = source.records().unwrap();
    assert_eq!(records.len(), 1);
    assert_eq!(records[0].position_seconds, 30);
    assert_eq!(records[0].series_title.as_deref(), Some("示例电影"));
    assert_eq!(records[0].poster_path.as_deref(), Some("https://img.example.com/a.jpg"));
    assert_eq!(records[0].episode_number, Some(1));
    let play_again = source.play_source(&ep1).unwrap();
    assert_eq!(play_again.position_seconds, 30);

    source.set_favorite(&detail_id, true).unwrap();
    source.set_watched(&ep1, true).unwrap();
    let favorites = source.favorites(1, 30).unwrap();
    assert_eq!(favorites.items.len(), 1);
    assert_eq!(favorites.items[0].id, detail_id);
    assert!(favorites.items[0].is_favorite);
    assert_eq!(source.detail(&ep1).unwrap().is_watched, Some(true));
    source.remove_play_record(&ep1).unwrap();
    assert!(source.records().unwrap().is_empty());

    // 重新登录后状态仍在
    drop(source);
    let mut again = CustomSource::new(&asset_config(&data_dir, "s1", &asset_id));
    again.login().unwrap();
    assert_eq!(again.favorites(1, 30).unwrap().items.len(), 1);
    assert_eq!(again.detail(&ep1).unwrap().is_watched, Some(true));

    // 删除实例后无引用则清理资产
    let removed = api::call("removeInstance", &json!({ "dataDir": data_dir, "instanceId": "s1", "assetId": asset_id }).to_string(), None).unwrap();
    assert_eq!(removed["assetRemoved"], true);
    assert!(!store::has_asset(&data_dir, &asset_id));
}

#[test]
fn encrypted_import_uses_builtin_key_and_detects_tamper() {
    let _guard = LoopbackGuard::enter();
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let key_b64 = crypto::builtin_key_text().unwrap().to_string();
    let key = crypto::parse_key(&key_b64).unwrap();
    let sealed = crypto::seal_container(
        UNIFIED_TEST_SCRIPT.as_bytes(),
        FormatCode::DvPlayerJs,
        b"",
        &key,
        Some([9u8; 24]),
    )
    .unwrap();
    assert!(crypto::looks_encrypted(&sealed));

    let content = b64(&sealed);
    let payload = json!({ "dataDir": data_dir, "source": "file", "name": "加密源.enc", "contentBase64": content }).to_string();
    let preview = api::call("preview", &payload, None).unwrap();
    assert_eq!(preview["locked"], false);
    assert_eq!(preview["needsKey"], false);
    assert_eq!(preview["encrypted"], true);
    assert_eq!(preview["format"], "dvplayer");
    let stage = preview["stagingId"].as_str().unwrap().to_string();
    assert!(!preview.to_string().contains(&key_b64));

    let wrong = crypto::generate_key_b64().unwrap();
    let err = api::call("preview", &payload, Some(&wrong)).unwrap_err();
    assert!(err.to_string().contains("密钥不正确") || err.to_string().contains("篡改"), "{err}");

    let confirmed = api::call(
        "confirm",
        &json!({ "dataDir": data_dir, "stagingId": stage, "sourceId": "enc1" }).to_string(),
        None,
    )
    .unwrap();
    let asset_id = confirmed["assetId"].as_str().unwrap().to_string();
    let package = store::read_package(&data_dir, &asset_id).unwrap();
    assert_eq!(&package[..5], b"DVENC");
    assert!(!package.windows(10).any(|w| w == b"registerSou"));
    let manifest_bytes = std::fs::read(store::manifest_path(&data_dir, &asset_id)).unwrap();
    assert!(!String::from_utf8_lossy(&manifest_bytes).contains(&key_b64));

    let mut source = CustomSource::new(&asset_config(&data_dir, "enc1", &asset_id));
    source.login().unwrap();
    assert_eq!(source.libraries().unwrap().len(), 2);

    let path = store::package_path(&data_dir, &asset_id);
    let mut bytes = std::fs::read(&path).unwrap();
    bytes[40] ^= 1;
    std::fs::write(&path, bytes).unwrap();
    let mut tampered = CustomSource::new(&asset_config(&data_dir, "enc1", &asset_id));
    assert!(tampered.login().unwrap_err().to_string().contains("篡改") || tampered.login().unwrap_err().to_string().contains("不正确"));
}

#[test]
fn tvbox_preview_reports_csp_and_lives_without_empty_server() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let sites: Vec<Value> = (0..98)
        .map(|i| json!({
            "key": format!("s{i}"),
            "name": format!("站点{i}"),
            "type": 3,
            "api": format!("csp_Foo{i}"),
            "searchable": if i % 2 == 0 { 1 } else { 0 },
            "ext": if i % 7 == 0 { json!({"a": 1}) } else if i % 7 == 1 { json!("") } else { Value::Null }
        }))
        .collect();
    let config = json!({
        "spider": "http://oss.example.com/a.jpg;md5;deadbeef",
        "wallpaper": "https://wall.example.com/a.jpg",
        "sites": sites,
        "lives": [
            {"name": "直播A", "type": 0, "url": "https://live.example.com/a.m3u"},
            {"name": "直播B", "type": 0, "url": "http://live.example.com/b.txt", "ua": "UA/1"}
        ],
        "parses": [{"name":"p1"},{"name":"p2"},{"name":"p3"},{"name":"p4"}],
        "ads": ["ad.example.com"],
        "headers": [{"host": "hls.example.com"}]
    });
    let preview = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "sample.json",
            "contentBase64": b64(config.to_string().as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(preview["format"], "tvbox");
    assert_eq!(preview["tvbox"]["counts"]["sites"], 98);
    assert_eq!(preview["tvbox"]["counts"]["supportedSites"], 0);
    assert_eq!(preview["tvbox"]["counts"]["unsupportedSites"], 98);
    assert_eq!(preview["tvbox"]["counts"]["lives"], 2);
    assert_eq!(preview["tvbox"]["counts"]["parses"], 4);
    assert_eq!(preview["tvbox"]["spiderDeclaredMd5"], true);
    assert_eq!(preview["canConfirm"], true); // 直播可单独确认
    assert_eq!(preview["permissions"]["http"], true);
    let sites_json = preview["tvbox"]["sites"].as_array().unwrap();
    assert!(sites_json.iter().all(|s| s["status"] == "unsupported"));
    assert!(sites_json[0]["reason"].as_str().unwrap().contains("外部爬虫"));
    assert_eq!(sites_json[0]["extKind"], "object");
    assert_eq!(preview["tvbox"]["lives"][1]["http"], true);
    assert_eq!(preview["tvbox"]["lives"][1]["hasUa"], true);
    // 不泄露 spider URL / 壁纸 / 广告地址
    let text = preview.to_string();
    assert!(!text.contains("oss.example.com"));
    assert!(!text.contains("wall.example.com"));
    assert!(!text.contains("ad.example.com"));
    assert!(!text.contains("deadbeef"));

    // 只有不支持的站点、没有直播 -> 不能生成空服务器
    let only_csp = json!({"sites": [{"key":"c","name":"C","type":3,"api":"csp_C"}]});
    let preview = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "only.json",
            "contentBase64": b64(only_csp.to_string().as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(preview["canConfirm"], false);
    let stage = preview["stagingId"].as_str().unwrap();
    let err = api::call(
        "confirm",
        &json!({ "dataDir": data_dir, "stagingId": stage, "sourceId": "x", "selectedSites": ["c"] }).to_string(),
        None,
    )
    .unwrap_err();
    assert!(err.to_string().contains("没有可用的站点") || err.to_string().contains("不受支持"));
}

#[test]
fn tvbox_http_json_adapter_browses_searches_details_and_plays() {
    let _guard = LoopbackGuard::enter();
    let server_base = Arc::new(Mutex::new(String::new()));
    let base_for_handler = server_base.clone();
    let server = TestServer::start(Arc::new(move |method, target, _headers| {
        if method != "GET" {
            return (405, vec![], b"method".to_vec());
        }
        let base = base_for_handler.lock().unwrap().clone();
        let (path, query) = target.split_once('?').unwrap_or((target, ""));
        let params: BTreeMap<String, String> = query
            .split('&')
            .filter_map(|p| p.split_once('=').map(|(k, v)| (k.to_string(), v.to_string())))
            .collect();
        let json_resp = |value: Value| {
            (
                200,
                vec![("Content-Type".into(), "application/json; charset=utf-8".into())],
                value.to_string().into_bytes(),
            )
        };
        match path {
            "/api.php" => {
                if params.get("ac").map(String::as_str) == Some("class") {
                    return json_resp(json!({"class": [
                        {"type_id": 1, "type_name": "电影"},
                        {"type_id": 2, "type_name": "连续剧"}
                    ]}));
                }
                if params.get("ac").map(String::as_str) == Some("detail") {
                    let ids = params.get("ids").map(String::as_str).unwrap_or("");
                    if ids == "1" {
                        return json_resp(json!({"list": [{
                            "vod_id": 1, "vod_name": "示例剧", "vod_pic": format!("{base}/img.jpg"),
                            "vod_content": "<p>剧情简介</p>", "type_name": "连续剧",
                            "vod_play_from": "线路A$$$网页",
                            "vod_play_url": format!("第1集$https://cdn.example.com/1.m3u8#第2集$https://cdn.example.com/2.m3u8$$$第1集${base}/page.html")
                        }]}));
                    }
                    if ids == "2" {
                        return json_resp(json!({"list": [{
                            "vod_id": 2, "vod_name": "示例电影", "vod_pic": format!("{base}/img2.jpg"),
                            "type_name": "电影",
                            "vod_play_from": "线路A",
                            "vod_play_url": "正片$https://cdn.example.com/movie.mp4"
                        }]}));
                    }
                    return json_resp(json!({"list": []}));
                }
                if params.get("wd").is_some() {
                    return json_resp(json!({"page": 1, "pagecount": 1, "total": 1, "list": [{
                        "vod_id": 2, "vod_name": "搜索电影", "type": "电影"
                    }]}));
                }
                let pg = params.get("pg").map(String::as_str).unwrap_or("1");
                if pg == "1" {
                    return json_resp(json!({"page": 1, "pagecount": 2, "total": 3, "list": [
                        {"vod_id": 1, "vod_name": "示例剧", "vod_pic": format!("{base}/img.jpg"), "vod_remarks": "更新至2集", "type_name": "连续剧"},
                        {"vod_id": 2, "vod_name": "示例电影", "vod_pic": format!("{base}/img2.jpg"), "vod_remarks": "HD", "type_name": "电影"}
                    ]}));
                }
                return json_resp(json!({"page": 2, "pagecount": 2, "total": 3, "list": [
                    {"vod_id": 3, "vod_name": "第三部", "type_name": "电影"}
                ]}));
            }
            "/img.jpg" => (200, vec![("Content-Type".into(), "image/jpeg".into())], vec![0xff, 0xd8]),
            "/page.html" => (200, vec![("Content-Type".into(), "text/html".into())], b"<html><body>not media</body></html>".to_vec()),
            _ => (404, vec![], b"not found".to_vec()),
        }
    }));
    let base = server.base();
    *server_base.lock().unwrap() = base.clone();

    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let config = json!({
        "sites": [{
            "key": "s1", "name": "示例站点", "type": 1, "api": format!("{base}/api.php"),
            "searchable": 1, "quickSearch": 1
        }]
    });
    let preview = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "tvbox.json",
            "contentBase64": b64(config.to_string().as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(preview["tvbox"]["counts"]["supportedSites"], 1);
    let stage = preview["stagingId"].as_str().unwrap().to_string();
    // 允许明文 HTTP 本地验证（真实用户需勾选确认；测试走 loopback 开关）
    let confirmed = api::call(
        "confirm",
        &json!({
            "dataDir": data_dir,
            "stagingId": stage,
            "sourceId": "tv1",
            "name": "示例 TVBox",
            "selectedSites": ["s1"],
            "allowHttpConfirmed": true,
        })
        .to_string(),
        None,
    )
    .unwrap();
    let asset_id = confirmed["assetId"].as_str().unwrap().to_string();
    // 站点 API 地址是 127.0.0.1，confirm 的 policy 没开 loopback 开关，
    // 所以 API 层探测会拒绝；改为直接校正状态与 manifest 做适配器端到端验证。
    let mut manifest = store::read_manifest(&data_dir, &asset_id).unwrap();
    manifest.permissions.http = true;
    manifest.allowed_hosts = vec!["127.0.0.1".into()];
    manifest.permissions.domains = vec!["127.0.0.1".into()];
    // ensure manifest site api host allowed; tvbox summary already has api URL
    store::write_manifest(&data_dir, &manifest).unwrap();
    let mut state = InstanceState::default();
    state.allow_http_confirmed = true;
    state.enabled_sites = vec!["s1".into()];
    state.default_site = Some("s1".into());
    store::save_state(&data_dir, "tv1", &state).unwrap();

    let mut source = CustomSource::new(&asset_config(&data_dir, "tv1", &asset_id));
    source.login().unwrap();
    let libraries = source.libraries().unwrap();
    assert_eq!(libraries.len(), 2);
    assert_eq!(libraries[0].title, "电影");
    let movie_lib = libraries[0].id.clone();
    let page1 = source.items(&movie_lib, 1, 1, &ListQuery::default()).unwrap();
    assert_eq!(page1.items.len(), 1);
    assert_eq!(page1.items[0].title, "示例剧");
    assert_eq!(page1.has_more(), true);
    assert_eq!(page1.total, 3);
    let page2 = source.items(&movie_lib, 2, 1, &ListQuery::default()).unwrap();
    assert_eq!(page2.items.len(), 1);
    assert_eq!(page2.has_more(), false);

    let found = source.search("电影").unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].title, "搜索电影");

    let detail_id = codec::encode("i", &["tv".into(), "s1".into(), "1".into()]);
    let detail = source.detail(&detail_id).unwrap();
    assert_eq!(detail.kind, crate::models::MediaKind::Series);
    assert_eq!(detail.season_count, Some(2));
    let seasons = source.children(&detail_id, 1, 30, &ListQuery::default()).unwrap();
    assert_eq!(seasons.items.len(), 2);
    let season1 = seasons.items[0].id.clone();
    let episodes = source.children(&season1, 1, 30, &ListQuery::default()).unwrap();
    assert_eq!(episodes.items.len(), 2);
    let play = source.play_source(&episodes.items[0].id).unwrap();
    assert_eq!(play.url, "https://cdn.example.com/1.m3u8");
    assert_eq!(play.title, "第1集");

    // 网页地址不能当直连媒体
    let season2 = seasons.items[1].id.clone();
    let ep_line2 = source.children(&season2, 1, 30, &ListQuery::default()).unwrap();
    let err = source.play_source(&ep_line2.items[0].id).unwrap_err();
    assert!(err.to_string().contains("网页") || err.to_string().contains("未识别"), "err={err}");
}

#[test]
fn dvplayer_adapter_http_crypto_store_and_media_proxy() {
    let _guard = LoopbackGuard::enter();
    let base_slot = Arc::new(Mutex::new(String::new()));
    let slot = base_slot.clone();
    let server = TestServer::start(Arc::new(move |_method, target, headers| {
        let base = slot.lock().unwrap().clone();
        let (path, _) = target.split_once('?').unwrap_or((target, ""));
        match path {
            "/api" => (
                200,
                vec![("Content-Type".into(), "application/json".into())],
                json!({ "ok": true, "base": base }).to_string().into_bytes(),
            ),
            "/m3u8" | "/nested.m3u8" => (
                200,
                vec![("Content-Type".into(), "application/vnd.apple.mpegurl".into())],
                b"#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg.ts\n#EXT-X-ENDLIST\n".to_vec(),
            ),
            "/seg.ts" => {
                if headers.get("x-test").map(String::as_str) != Some("1") {
                    return (403, vec![], b"missing header".to_vec());
                }
                (206, vec![("Content-Type".into(), "video/mp2t".into()), ("Content-Range".into(), "bytes 0-3/4".into())], b"DATA".to_vec())
            }
            _ => (404, vec![], b"not found".to_vec()),
        }
    }));
    let base = server.base();
    *base_slot.lock().unwrap() = base.clone();
    let script = format!(
        r##"
(function () {{
  const core = globalThis.dvplayer;
  const BASE = {base_json};
  const decode = s => new Uint8Array(atob(s).split('').map(c => c.charCodeAt(0)));
  const encode = bytes => btoa(String.fromCharCode.apply(null, bytes));
  core.registerSource({{
    schema: 1, id: "dvplayer.test", name: "合成 DVPlayer", version: "1.0.0",
    publisher: "dvplayer", capabilities: ["http", "crypto", "storage", "media"],
    async libraries() {{ return [{{ id: "lib1", title: "示例库", category: "series" }}]; }},
    async list(env, req) {{
      const res = await core.http.request({{ method: "GET", url: BASE + "/api?page=" + req.page, timeoutMs: 5000, maxBytes: 50000 }});
      if (res.status !== 200) throw new Error("http " + res.status);
      const data = JSON.parse(atob(res.body));
      const hash = core.crypto.hash("sha256", btoa("abc"));
      await core.store.set("hash", hash);
      const previous = await core.store.get("hash");
      const aes = core.crypto.aes({{ decrypt: false, cipher: "cbc", key: btoa("0123456789abcdef"), iv: btoa("abcdef0123456789"), data: btoa("secret"), padding: "pkcs7" }});
      const round = core.crypto.aes({{ decrypt: true, cipher: "cbc", key: btoa("0123456789abcdef"), iv: btoa("abcdef0123456789"), data: aes.data, padding: "pkcs7" }});
      if (atob(round.data) !== "secret") throw new Error("aes roundtrip");
      const random = core.crypto.random(8);
      if (random.length < 8) throw new Error("random");
      return {{
        items: [
          {{ id: "series:1", title: "接口:" + data.ok, kind: "series", posterPath: BASE + "/img.jpg", episodeCount: 2, playItemId: "ep:1" }},
          {{ id: "series:2", title: previous === hash ? "hash-ok" : "hash-bad", kind: "series" }}
        ],
        page: req.page, pageSize: req.pageSize || 30, total: 2, hasMore: false, nextCursor: null
      }};
    }},
    async search(env, req) {{ return {{ items: [{{ id: "series:2", title: "搜索:" + req.query, kind: "series" }}], page: 1, pageSize: 30, total: 1, hasMore: false }}; }},
    async detail(env, req) {{
      return {{ id: req.id, title: "示例剧", kind: "series", posterPath: BASE + "/img.jpg", overview: "简介", episodeCount: 2, playItemId: "ep:1" }};
    }},
    async children(env, req) {{
      return {{ items: [
        {{ id: "ep:1", title: "第1集", kind: "episode", episodeNumber: 1, parentId: req.parentId }},
        {{ id: "ep:2", title: "第2集", kind: "episode", episodeNumber: 2, parentId: req.parentId }}
      ], page: req.page, pageSize: req.pageSize, total: 2, hasMore: false }};
    }},
    async play(env, req) {{
      if (req.itemId !== "ep:1") return {{ itemId: req.itemId, sources: [{{ id: "main", name: "480P", url: BASE + "/direct.mp4", mime: "video/mp4", headers: [] }}] }};
      return {{ itemId: req.itemId, sources: [{{
        id: "main", name: "1080P", url: BASE + "/m3u8", mime: "application/vnd.apple.mpegurl",
        headers: [{{ name: "Referer", value: BASE + "/" }}], downloadable: false,
        manifest: "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg.ts\n#EXT-X-ENDLIST\n",
        processor: {{ playlist: true, request: true, context: {{ sessionId: "s1" }} }}
      }}] }};
    }},
    media: {{
      async playlist(env, req) {{
        if (!req.context || req.context.sessionId !== "s1") throw new Error("bad context");
        return {{ manifest: "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg.ts\n#EXT-X-ENDLIST\n", baseUrl: BASE + "/m3u8", headers: {{}} }};
      }},
      async request(env, req) {{
        return {{ url: req.url, headers: {{ "X-Test": "1" }} }};
      }}
    }}
  }});
}})();
"##,
        base_json = serde_json::to_string(&base).unwrap()
    );

    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "cs-dvp".into(),
        format: "dvplayer".into(),
        display_name: "合成 DVPlayer".into(),
        version: "1.0.0".into(),
        definition_id: "dvplayer.test".into(),
        permissions: crate::custom::store::Permissions {
            domains: vec!["127.0.0.1".into()],
            capabilities: vec!["http".into(), "crypto".into(), "storage".into(), "media".into()],
            unsupported: vec![],
            http: true,
            ..Default::default()
        },
        allowed_hosts: vec!["127.0.0.1".into()],
        encrypted: false,
        trust: "unsigned".into(),
        ..AssetManifest::default()
    };
    let mut state = InstanceState::default();
    state.allow_http_confirmed = true;
    write_asset(&data_dir, "dvp1", &manifest, script.as_bytes(), &state);

    let mut source = CustomSource::new(&asset_config(&data_dir, "dvp1", "cs-dvp"));
    source.login().unwrap();
    assert_eq!(source.name(), "合成 DVPlayer");
    let libraries = source.libraries().unwrap();
    assert_eq!(libraries.len(), 1);
    let lib_id = libraries[0].id.clone();
    let page = source.items(&lib_id, 1, 30, &ListQuery::default()).unwrap();
    assert_eq!(page.items.len(), 2);
    assert_eq!(page.items[0].title, "接口:true");
    assert_eq!(page.items[1].title, "hash-ok");
    // 脚本存储落到实例状态
    let persisted = store::load_state(&data_dir, "dvp1").unwrap();
    assert_eq!(persisted.store.get("hash").map(String::as_str), Some("ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0="));

    let found = source.search("剧").unwrap();
    assert_eq!(found[0].title, "搜索:剧");

    let detail_id = codec::encode("i", &["series:1".into()]);
    let detail = source.detail(&detail_id).unwrap();
    assert_eq!(detail.title, "示例剧");
    assert_eq!(detail.play_item_id.as_deref(), Some(codec::encode("i", &["ep:1".into()]).as_str()));
    let children = source.children(&detail_id, 1, 30, &ListQuery::default()).unwrap();
    assert_eq!(children.items.len(), 2);
    let ep1 = children.items[0].id.clone();
    let ep2 = children.items[1].id.clone();

    let play = source.play_source(&ep1).unwrap();
    assert!(play.url.starts_with("http://127.0.0.1:"), "{}", play.url);
    assert!(!play.is_direct);
    // 通过会话代理取清单和分片
    let (status, headers, body) = http_get_raw(&play.url, &[]);
    assert_eq!(status, 200);
    let playlist = String::from_utf8(body).unwrap();
    assert!(playlist.starts_with("#EXTM3U"), "{playlist}");
    let seg_line = playlist.lines().find(|l| !l.starts_with('#') && !l.trim().is_empty()).unwrap().trim().to_string();
    assert!(seg_line.starts_with('/'), "{seg_line}");
    let port = url::Url::parse(&play.url).unwrap().port().unwrap();
    let seg_url = format!("http://127.0.0.1:{port}{seg_line}");
    let (seg_status, _seg_headers, seg_body) = http_get_raw(&seg_url, &[("Range", "bytes=0-3")]);
    assert_eq!(seg_status, 206);
    assert_eq!(seg_body, b"DATA");
    assert!(headers.is_empty() || headers.contains_key("content-length"));

    // 直接流（无 processor）不经过代理
    let direct = source.play_source(&ep2).unwrap();
    assert_eq!(direct.url, format!("{base}/direct.mp4"));
    assert!(direct.is_direct);
}

#[test]
fn live_validation_distinguishes_channel_list_hls_media_and_html() {
    let server = TestServer::start(Arc::new(|_method, target, _headers| {
        let (path, _) = target.split_once('?').unwrap_or((target, ""));
        match path {
            "/channels.m3u" => (
                200,
                vec![],
                "#EXTM3U\n#EXTINF:-1 group-title=\"央视\",CCTV1\nhttp://127.0.0.1/a.m3u8\n#EXTINF:-1 group-title=\"卫视\",湖南卫视\nhttp://127.0.0.1/b.m3u8\n"
                    .as_bytes()
                    .to_vec(),
            ),
            "/genre.txt" => (200, vec![], "央视,#genre#\nCCTV1,http://127.0.0.1/c.m3u8\n".as_bytes().to_vec()),
            "/media.m3u8" => (
                200,
                vec![],
                b"#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg.ts\n#EXT-X-ENDLIST\n".to_vec(),
            ),
            "/page.html" => (200, vec![], b"<!doctype html><html></html>".to_vec()),
            _ => (404, vec![], b"".to_vec()),
        }
    }));
    let base = server.base();
    let policy = crate::custom::net::NetworkPolicy::for_tests();
    let live = |path: &str| TvBoxLiveSummary {
        name: "L".into(),
        live_type: 0,
        url: format!("{base}{path}"),
        ua: String::new(),
        referer: String::new(),
        status: "validate".into(),
        reason: String::new(),
        http: true,
    };
    let cancel = crate::custom::net::CancelToken::new();
    let deadline = std::time::Instant::now() + Duration::from_secs(5);

    let (count, groups) = tvbox::validate_live(&policy, &live("/channels.m3u"), &cancel, deadline).unwrap();
    assert_eq!(count, 2);
    assert!(groups.contains(&"央视".to_string()));
    let (count, _) = tvbox::validate_live(&policy, &live("/genre.txt"), &cancel, deadline).unwrap();
    assert_eq!(count, 1);
    let err = tvbox::validate_live(&policy, &live("/media.m3u8"), &cancel, deadline).unwrap_err();
    assert!(err.contains("单条 HLS"), "{err}");
    let err = tvbox::validate_live(&policy, &live("/page.html"), &cancel, deadline).unwrap_err();
    assert!(err.contains("网页"), "{err}");
}

#[test]
fn ffi_custom_call_round_trip_and_error_code() {
    use std::ffi::{CStr, CString};
    let read = |text: *mut std::os::raw::c_char| -> Value {
        assert!(!text.is_null());
        let parsed = unsafe { CStr::from_ptr(text) }.to_str().unwrap().to_string();
        unsafe { crate::ffi::dv_string_free(text) };
        serde_json::from_str(&parsed).unwrap()
    };
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let op = CString::new("preview").unwrap();
    let payload = CString::new(
        json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "合成.js",
            "contentBase64": b64(UNIFIED_TEST_SCRIPT.as_bytes()),
        })
        .to_string(),
    )
    .unwrap();
    let envelope = read(crate::ffi::dv_custom_call(op.as_ptr(), payload.as_ptr(), std::ptr::null()));
    assert_eq!(envelope["ok"], true);
    assert_eq!(envelope["data"]["format"], "dvplayer");
    let bad_op = CString::new("not-an-operation").unwrap();
    let envelope = read(crate::ffi::dv_custom_call(bad_op.as_ptr(), payload.as_ptr(), std::ptr::null()));
    assert_eq!(envelope["ok"], false);
    assert_eq!(envelope["errorCode"], "UNSUPPORTED");
    assert!(!envelope.to_string().contains("registerSource"));
}

#[test]
fn url_subscription_html_json_hex_and_warehouse_selection() {
    let _guard = LoopbackGuard::enter();
    let base_slot = Arc::new(Mutex::new(String::new()));
    let accept_log = Arc::new(Mutex::new(Vec::<String>::new()));
    let base_handler = base_slot.clone();
    let accept_handler = accept_log.clone();
    let server = TestServer::start(Arc::new(move |_method, target, headers| {
        let base = base_handler.lock().unwrap().clone();
        let (path, _) = target.split_once('?').unwrap_or((target, ""));
        let json_resp = |value: Value| {
            (
                200,
                vec![("Content-Type".into(), "application/json; charset=utf-8".into())],
                value.to_string().into_bytes(),
            )
        };
        match path {
            "/config.json" => {
                accept_handler
                    .lock()
                    .unwrap()
                    .push(headers.get("accept").cloned().unwrap_or_default());
                json_resp(json!({ "sites": [{
                    "key": "s1", "name": "站点一", "type": 1, "api": format!("{base}/api.php")
                }] }))
            }
            "/sub.json" => json_resp(json!({ "sites": [{
                "key": "w1", "name": "子仓站点", "type": 1, "api": format!("{base}/api.php")
            }] })),
            "/multi" => json_resp(json!({
                "urls": [{ "name": "子仓", "url": format!("{base}/sub.json") }]
            })),
            "/page" => (
                200,
                vec![("Content-Type".into(), "text/html".into())],
                b"<!doctype html><html><body>fill this URL into the client</body></html>".to_vec(),
            ),
            "/hex" => (200, vec![], vec![b'a'; 128]),
            _ => (404, vec![], Vec::new()),
        }
    }));
    let base = server.base();
    *base_slot.lock().unwrap() = base.clone();
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let preview_url = |path: &str| {
        api::call(
            "preview",
            &json!({
                "dataDir": data_dir,
                "source": "url",
                "url": format!("{base}{path}"),
                "allowHttp": true,
            })
            .to_string(),
            None,
        )
    };
    let preview = preview_url("/config.json").unwrap();
    assert_eq!(preview["format"], "tvbox");
    assert_eq!(preview["tvbox"]["counts"]["supportedSites"], 1);
    assert_eq!(preview["canConfirm"], true);
    assert!(accept_log.lock().unwrap()[0].to_ascii_lowercase().contains("application/json"));

    let err = preview_url("/page").unwrap_err();
    assert!(err.to_string().contains("网页"), "{err}");
    let err = preview_url("/hex").unwrap_err();
    assert!(err.to_string().contains("未支持的封装"), "{err}");

    let multi = preview_url("/multi").unwrap();
    assert_eq!(multi["canConfirm"], false);
    assert_eq!(multi["requiresWarehouseSelection"], true);
    let stage = multi["stagingId"].as_str().unwrap().to_string();
    let selected = api::call(
        "selectWarehouse",
        &json!({ "dataDir": data_dir, "stagingId": stage, "index": 0, "allowHttp": true }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(selected["format"], "tvbox");
    assert_eq!(selected["tvbox"]["sites"][0]["key"], "w1");
    assert_eq!(selected["canConfirm"], true);
}

#[test]
fn update_asset_settings_and_refresh_keep_old_state_and_rollback() {
    let _guard = LoopbackGuard::enter();
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();

    // 初始导入 + 确认 + 一条收藏/进度。
    let preview = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "合成.js",
            "contentBase64": b64(UNIFIED_TEST_SCRIPT.as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    let stage = preview["stagingId"].as_str().unwrap().to_string();
    let confirmed = api::call(
        "confirm",
        &json!({ "dataDir": data_dir, "stagingId": stage, "sourceId": "s1", "name": "合成源" }).to_string(),
        None,
    )
    .unwrap();
    let asset_id = confirmed["assetId"].as_str().unwrap().to_string();
    let mut source = CustomSource::new(&asset_config(&data_dir, "s1", &asset_id));
    source.login().unwrap();
    let detail_id = codec::encode("i", &["101".into()]);
    source.set_favorite(&detail_id, true).unwrap();
    let query = ListQuery::default();
    let seasons = source.children(&detail_id, 1, 30, &query).unwrap();
    let episodes = source.children(&seasons.items[0].id, 1, 30, &query).unwrap();
    let ep_id = episodes.items[0].id.clone();
    source.report_progress(&ep_id, 42, 120).unwrap();
    let old_fingerprint = store::read_manifest(&data_dir, &asset_id).unwrap().fingerprint;

    // 新文件新增域名和版本：未确认时不覆盖旧包/旧清单与应用状态。
    let updated_script = format!(
        "const NEW_HOST = \"https://new.example.com/\";\n{}",
        UNIFIED_TEST_SCRIPT.replace("version: \"1.0.1\"", "version: \"1.0.2\"")
    );
    let preview2 = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "合成2.js",
            "contentBase64": b64(updated_script.as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    let stage2 = preview2["stagingId"].as_str().unwrap().to_string();
    let pending = api::call(
        "updateAsset",
        &json!({ "dataDir": data_dir, "assetId": asset_id, "stagingId": stage2 }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(pending["updated"], false);
    assert_eq!(pending["requiresConfirmation"], true);
    let changes = pending["changes"].as_array().unwrap();
    assert!(changes.iter().any(|c| c.as_str().unwrap_or("").contains("内容已变化")));
    assert!(changes.iter().any(|c| c.as_str().unwrap_or("").contains("new.example.com")));
    assert_eq!(store::read_manifest(&data_dir, &asset_id).unwrap().fingerprint, old_fingerprint);
    let mut old_source = CustomSource::new(&asset_config(&data_dir, "s1", &asset_id));
    old_source.login().unwrap();
    assert_eq!(old_source.favorites(1, 30).unwrap().items.len(), 1);
    assert_eq!(old_source.records().unwrap()[0].position_seconds, 42);

    let done = api::call(
        "updateAsset",
        &json!({ "dataDir": data_dir, "assetId": asset_id, "stagingId": stage2, "confirmChanges": true }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(done["updated"], true);
    let manifest = store::read_manifest(&data_dir, &asset_id).unwrap();
    assert_eq!(manifest.version, "1.0.2");
    assert_eq!(manifest.previous_fingerprint.as_deref(), Some(old_fingerprint.as_str()));
    assert!(manifest.allowed_hosts.iter().any(|h| h == "new.example.com"));
    let mut source = CustomSource::new(&asset_config(&data_dir, "s1", &asset_id));
    source.login().unwrap();
    assert_eq!(source.favorites(1, 30).unwrap().items.len(), 1);
    assert_eq!(source.records().unwrap()[0].position_seconds, 42);

    // 设置里的新站点地址必须显式确认后才写入授权域名。
    let err = api::call(
        "updateSettings",
        &json!({
            "dataDir": data_dir, "assetId": asset_id, "instanceId": "s1",
            "settings": { "site": "https://another.example.com/" }
        })
        .to_string(),
        None,
    )
    .unwrap_err();
    match err {
        crate::error::MediaError::Custom { code, .. } => assert_eq!(code, "CONFIRM_REQUIRED"),
        other => panic!("unexpected error {other:?}"),
    }
    api::call(
        "updateSettings",
        &json!({
            "dataDir": data_dir, "assetId": asset_id, "instanceId": "s1",
            "settings": { "site": "https://another.example.com/" }, "confirmHosts": true
        })
        .to_string(),
        None,
    )
    .unwrap();
    let manifest = store::read_manifest(&data_dir, &asset_id).unwrap();
    assert!(manifest.allowed_hosts.iter().any(|h| h == "another.example.com"));
    let info = api::call(
        "instanceInfo",
        &json!({ "dataDir": data_dir, "instanceId": "s1", "assetId": asset_id }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(info["settings"]["site"], "https://another.example.com/");
    assert_eq!(info["allowHttpConfirmed"], false);
    assert_eq!(info["manifest"]["format"], "dvplayer");

    // 在线订阅刷新：坏响应保留旧版本；脚本变化需确认后替换。
    let mode = Arc::new(Mutex::new("script1".to_string()));
    let mode_handler = mode.clone();
    let server = TestServer::start(Arc::new(move |_method, _target, _headers| {
        let current = mode_handler.lock().unwrap().clone();
        let body = match current.as_str() {
            "script1" => UNIFIED_TEST_SCRIPT.as_bytes().to_vec(),
            "html" => b"<!doctype html><html>blocked</html>".to_vec(),
            _ => format!(
                "const NEW_HOST = \"https://new.example.com/\";\n{}",
                UNIFIED_TEST_SCRIPT.replace("version: \"1.0.1\"", "version: \"1.0.2\"")
            )
            .into_bytes(),
        };
        (200, vec![("Content-Type".into(), "text/plain".into())], body)
    }));
    let sub_url = format!("{}/sub.js", server.base());
    let url_preview = api::call(
        "preview",
        &json!({ "dataDir": data_dir, "source": "url", "url": sub_url, "allowHttp": true }).to_string(),
        None,
    )
    .unwrap();
    let url_stage = url_preview["stagingId"].as_str().unwrap().to_string();
    let url_confirmed = api::call(
        "confirm",
        &json!({ "dataDir": data_dir, "stagingId": url_stage, "sourceId": "s2", "name": "在线源" }).to_string(),
        None,
    )
    .unwrap();
    let url_asset = url_confirmed["assetId"].as_str().unwrap().to_string();
    *mode.lock().unwrap() = "html".to_string();
    let err = api::call(
        "refresh",
        &json!({ "dataDir": data_dir, "assetId": url_asset, "allowHttp": true }).to_string(),
        None,
    )
    .unwrap_err();
    assert!(err.to_string().contains("网页"), "{err}");
    let manifest = store::read_manifest(&data_dir, &url_asset).unwrap();
    assert_eq!(manifest.version, "1.0.1");
    *mode.lock().unwrap() = "script2".to_string();
    let pending = api::call(
        "refresh",
        &json!({ "dataDir": data_dir, "assetId": url_asset, "allowHttp": true }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(pending["updated"], false);
    assert_eq!(pending["requiresConfirmation"], true);
    let updated = api::call(
        "refresh",
        &json!({ "dataDir": data_dir, "assetId": url_asset, "allowHttp": true, "confirmChanges": true }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(updated["updated"], true);
    assert_eq!(store::read_manifest(&data_dir, &url_asset).unwrap().version, "1.0.2");
}

#[test]
fn v2_image_fetch_retries_one_transient_rejection() {
    let _guard = LoopbackGuard::enter();
    let hits = Arc::new(AtomicUsize::new(0));
    let counted = hits.clone();
    let sealed = crypto::aes(false, "cbc", &[0; 16], &[0; 16], b"\xff\xd8\xff", "pkcs7").unwrap();
    let server = TestServer::start(Arc::new(move |method: &str, target: &str, _headers| {
        if target != "/pic.jpg" {
            return (404, vec![], b"not found".to_vec());
        }
        let seen = counted.fetch_add(1, Ordering::SeqCst);
        // 第一枪是站点偶发的 403（签名 / 限流），同一个地址第二次就能拿到图。
        if seen == 0 && method == "GET" {
            return (403, vec![], b"forbidden".to_vec());
        }
        (200, vec![("Content-Type".into(), "image/jpeg".into())], sealed.clone())
    }));
    let script = r#"
dvplayer.registerSource({
  schema: 2, id: "dvplayer.test.image", name: "图片重试", version: "1",
  features: ["libraries", "image"],
  permissions: { domains: ["127.0.0.1"], imageDomains: ["127.0.0.1"], mediaDomains: [],
    capabilities: ["http", "crypto"] },
  libraries: async () => [],
  list: async () => ({ items: [] }),
  detail: async () => ({}),
  play: async () => ({ sources: [] }),
  image: async (ctx, req) => ({ url: req.url, decode: {
    algorithm: "aes-cbc", key: "00000000000000000000000000000000",
    iv: "00000000000000000000000000000000", padding: "pkcs7" } })
});
"#;
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "cs-image".into(),
        format: "dvplayer".into(),
        display_name: "图片重试".into(),
        version: "1".into(),
        definition_id: "dvplayer.test.image".into(),
        permissions: crate::custom::store::Permissions {
            domains: vec!["127.0.0.1".into()],
            image_domains: vec!["127.0.0.1".into()],
            capabilities: vec!["http".into(), "crypto".into()],
            http: true,
            ..Default::default()
        },
        ..AssetManifest::default()
    };
    let mut state = InstanceState::default();
    state.allow_http_confirmed = true;
    write_asset(&data_dir, "img1", &manifest, script.as_bytes(), &state);
    let mut source = CustomSource::new(&asset_config(&data_dir, "img1", "cs-image"));
    source.login().unwrap();
    let image = source.image_source(&format!("{}/pic.jpg", server.base())).unwrap();
    assert!(image.url.starts_with("file://"), "{}", image.url);
    let local = url::Url::parse(&image.url).unwrap().to_file_path().unwrap();
    let bytes = std::fs::read(&local).unwrap();
    assert_eq!(&bytes[..3], &[0xff, 0xd8, 0xff]);
    assert_eq!(hits.load(Ordering::SeqCst), 2);
    // 第二次命中磁盘缓存：不再发 HTTP，也不再解密。
    let again = source.image_source(&format!("{}/pic.jpg", server.base())).unwrap();
    assert_eq!(again.url, image.url);
    assert_eq!(hits.load(Ordering::SeqCst), 2);
}

#[test]
fn dvplayer_registration_allows_local_crypto_before_definition() {
    let script = r#"
(function () {
  const core = globalThis.dvplayer;
  const nonce = core.crypto.random(8);
  if (!nonce || nonce.length < 8) throw new Error("nonce");
  core.registerSource({
    schema: 1, id: "dvplayer.regtest", name: "注册合成源", version: "1.0.0",
    publisher: "dvplayer", capabilities: ["http", "crypto", "storage"],
    libraries: async () => [],
    list: async () => ({ items: [] }),
    detail: async () => ({}),
    play: async () => ({ sources: [] })
  });
})();
"#;
    let registered = crate::custom::js::inspect_registration(script.as_bytes(), Duration::from_secs(5)).unwrap();
    assert_eq!(registered.kind, crate::custom::js::ScriptKind::DvPlayer);
    let definition = crate::custom::dvplayer::parse_definition(&registered.definition).unwrap();
    assert_eq!(definition.name, "注册合成源");
}

#[test]
fn live_programmes_normalize_time_and_keep_opaque_play_ids() {
    let script = r#"
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.live", name: "直播合成", version: "1",
  capabilities: ["http", "live"],
  libraries: async () => [{ id: "cctv", title: "CCTV", category: "live" }],
  list: async () => ({ items: [{ id: "channel:tv:1", title: "CCTV-1", kind: "series" }], page: 1, total: 1 }),
  detail: async (env, req) => ({ id: req.id, title: "CCTV-1", kind: "series" }),
  children: async () => ({ items: [] }),
  programmes: async () => ({ items: [
    { id: "p1", title: "正在播", startTime: 1000, endTime: 4600, catchup: true, playItemId: "catchup:tv:1:1000:4600" },
    { id: "p2", title: "已结束", startTime: 100, endTime: 900, catchup: true, playItemId: { kind: "episode", id: "catchup:tv:1:100:900" } },
    { id: "p3", title: "未开始", startTime: 9999999999, endTime: 10000000000, catchup: true }
  ] }),
  play: async (env, req) => ({ itemId: req.itemId, sources: [{
    id: "main", name: "1080P", url: "https://cdn.example.com/live.m3u8",
    mime: "application/vnd.apple.mpegurl", headers: [] }] })
});
"#;
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "cs-live".into(),
        format: "dvplayer".into(),
        display_name: "直播合成".into(),
        version: "1".into(),
        definition_id: "dvplayer.test.live".into(),
        permissions: crate::custom::store::Permissions {
            domains: vec![],
            capabilities: vec!["http".into(), "live".into()],
            unsupported: vec![],
            http: false,
            ..Default::default()
        },
        ..AssetManifest::default()
    };
    write_asset(&data_dir, "live1", &manifest, script.as_bytes(), &InstanceState::default());
    let mut source = CustomSource::new(&asset_config(&data_dir, "live1", "cs-live"));
    source.login().unwrap();
    let libraries = source.libraries().unwrap();
    assert_eq!(libraries[0].category, "live");
    let channel = source.items(&libraries[0].id, 1, 30, &ListQuery::default()).unwrap().items[0].clone();
    let programmes = source.live_programmes(&channel.id, true).unwrap();
    assert_eq!(programmes.len(), 3);
    assert_eq!(programmes[0].title, "已结束");
    assert_eq!(programmes[0].start_ms, 100_000);
    assert_eq!(programmes[0].end_ms, Some(900_000));
    assert!(programmes[0].can_catchup);
    assert_eq!(programmes[0].play_item_id.as_deref(), Some(codec::encode("i", &["catchup:tv:1:100:900".into()]).as_str()));
    let unstarted = programmes.iter().find(|p| p.title == "未开始").unwrap();
    assert!(!unstarted.can_catchup);
    assert!(unstarted.play_item_id.is_none());
    let live = source.play_source(&channel.id).unwrap();
    assert!(live.url.ends_with("/live.m3u8"));
}

#[test]
fn records_repair_retries_legacy_and_transient_failures_and_persists_metadata() {
    let script = r#"
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.meta", name: "记录合成", version: "1",
  capabilities: ["http", "storage"],
  libraries: async () => [],
  list: async () => ({ items: [] }),
  detail: async (env, req) => ({ id: req.id, title: "整剧", kind: "series" }),
  children: async () => ({ items: [] }),
  play: async () => ({ sources: [] }),
  async resolveMeta(env, req) {
    const calls = Number(await dvplayer.store.get("calls") || 0) + 1;
    await dvplayer.store.set("calls", String(calls));
    if (calls === 1) return null;
    if (req.itemId === "episode:1:2") {
      return { title: "第2集", kind: "episode", seriesTitle: "整剧", episodeNumber: 2 };
    }
    if (req.itemId !== "episode:1:1") throw Error("unexpected item");
    return {
      itemId: req.itemId, title: "第1集", kind: "episode", seriesId: "series:1",
      parentId: "season:1", seriesTitle: "整剧",
      posterPath: "https://img.example.com/cover.jpg", episodeNumber: 1
    };
  }
});
"#;
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "cs-meta".into(),
        format: "dvplayer".into(),
        display_name: "记录合成".into(),
        version: "1".into(),
        definition_id: "dvplayer.test.meta".into(),
        permissions: crate::custom::store::Permissions {
            domains: vec!["img.example.com".into()],
            capabilities: vec!["http".into(), "storage".into()],
            unsupported: vec![],
            http: false,
            ..Default::default()
        },
        allowed_hosts: vec!["img.example.com".into()],
        ..AssetManifest::default()
    };
    let mut state = InstanceState::default();
    let ep = codec::encode("i", &["episode:1:1".into()]);
    state.records.push(crate::models::PlayRecord {
        item_id: ep.clone(),
        title: "播放记录".into(),
        source_id: "meta1".into(),
        position_seconds: 12,
        duration_seconds: 60,
        last_played: Some(1_700_000_000),
        ..Default::default()
    });
    write_asset(&data_dir, "meta1", &manifest, script.as_bytes(), &state);
    let mut legacy = serde_json::to_value(&state).unwrap();
    legacy["metaAttempted"] = json!([ep]);
    store::write_json(&store::state_path(&data_dir, "meta1"), &legacy).unwrap();
    let config = asset_config(&data_dir, "meta1", "cs-meta");
    let mut source = CustomSource::new(&config);
    source.login().unwrap();
    assert_eq!(source.records().unwrap()[0].position_seconds, 12);
    assert_eq!(source.records().unwrap()[0].title, "播放记录");
    let first = store::load_state(&data_dir, "meta1").unwrap();
    assert_eq!(first.store["calls"], "1");
    drop(source);

    let mut source = CustomSource::new(&config);
    source.login().unwrap();
    let records = source.records().unwrap();
    assert_eq!(records.len(), 1);
    assert_eq!(records[0].title, "第1集");
    assert_eq!(records[0].series_title.as_deref(), Some("整剧"));
    assert_eq!(records[0].poster_path.as_deref(), Some("https://img.example.com/cover.jpg"));
    assert_eq!(records[0].episode_number, Some(1));
    assert_eq!(records[0].parent_id, Some(codec::encode("i", &["season:1".into()])));
    assert_eq!(records[0].series_id, Some(codec::encode("i", &["series:1".into()])));
    let saved = store::load_state(&data_dir, "meta1").unwrap();
    assert_eq!(saved.records[0].title, "第1集");
    assert_eq!(saved.records[0].series_title, records[0].series_title);
    assert_eq!(saved.records[0].poster_path, records[0].poster_path);
    assert_eq!(saved.records[0].position_seconds, 12);
    assert_eq!(saved.records[0].last_played, Some(1_700_000_000));
    drop(source);

    let mut source = CustomSource::new(&config);
    source.login().unwrap();
    assert_eq!(source.records().unwrap()[0].title, "第1集");
    assert_eq!(store::load_state(&data_dir, "meta1").unwrap().store["calls"], "2");
    drop(source);

    let mut partial = saved;
    let next = codec::encode("i", &["episode:1:2".into()]);
    partial.meta.insert(next.clone(), store::ItemMeta {
        item_id: next.clone(),
        title: "第2集".into(),
        kind: crate::models::MediaKind::Episode,
        poster_path: Some("https://img.example.com/episode.jpg".into()),
        ..Default::default()
    });
    store::save_state(&data_dir, "meta1", &partial).unwrap();
    let mut source = CustomSource::new(&config);
    source.login().unwrap();
    source.report_progress(&next, 7, 60).unwrap();
    let records = source.records().unwrap();
    let second = records.iter().find(|r| r.item_id == next).unwrap();
    assert_eq!(second.series_title.as_deref(), Some("整剧"));
    assert_eq!(second.poster_path.as_deref(), Some("https://img.example.com/episode.jpg"));
    assert_eq!(second.position_seconds, 7);
}

#[test]
fn records_repair_uses_cached_parent_without_resolver_for_old_and_new_episodes() {
    let script = br#"
dvplayer.registerSource({
  schema: 1, id: "dvplayer.test.parent", name: "Parent", version: "1",
  libraries: async () => [], list: async () => ({ items: [] }),
  detail: async (env, req) => ({
    id: req.id, title: "Series", kind: "series", posterPath: "https://img.example.com/p.jpg"
  }),
  children: async () => ({ items: [{ id: "new", title: "Episode 2", kind: "episode", episodeNumber: 2 }] }),
  play: async () => ({ sources: [] })
});
"#;
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "cs-parent".into(),
        definition_id: "dvplayer.test.parent".into(),
        allowed_hosts: vec!["img.example.com".into()],
        ..AssetManifest::default()
    };
    let parent = codec::encode("i", &["series".into()]);
    let mut state = InstanceState::default();
    state.records.push(crate::models::PlayRecord {
        item_id: codec::encode("i", &["old".into()]),
        title: "Episode 1".into(),
        parent_id: Some(parent.clone()),
        source_id: "parent1".into(),
        position_seconds: 17,
        ..Default::default()
    });
    write_asset(&data_dir, "parent1", &manifest, script, &state);
    let mut source = CustomSource::new(&asset_config(&data_dir, "parent1", "cs-parent"));
    source.login().unwrap();
    assert!(source.records().unwrap()[0].series_title.is_none());
    let items = source.children(&parent, 1, 10, &ListQuery::default()).unwrap();
    source.report_progress(&items.items[0].id, 5, 60).unwrap();
    let records = source.records().unwrap();
    assert_eq!(records[0].title, "Episode 2");
    assert_eq!(records[1].title, "Episode 1");
    assert_eq!(records[1].position_seconds, 17);
    let saved = store::load_state(&data_dir, "parent1").unwrap();
    for record in &saved.records {
        assert_eq!(record.series_title.as_deref(), Some("Series"));
        assert_eq!(record.poster_path.as_deref(), Some("https://img.example.com/p.jpg"));
    }
}

#[test]
fn cache_is_local_and_season_search_keeps_exact_counts_and_refs() {
    let dir = tempfile::tempdir().unwrap();
    let data = dir.path().to_str().unwrap();
    let script = br#"
dvplayer.registerSource({
  schema:2, revision:1, id:"test.seasons", name:"Seasons", version:"1",
  features:["libraries","search"], permissions:{domains:[],mediaDomains:[],imageDomains:[],capabilities:["storage"]},
  async libraries(env) {
    if (!await env.cache.get("index:0")) {
      const chunk = "local-only-marker" + "x".repeat(1048576-17);
      for (let i=0;i<10;i++) await env.cache.set("index:"+i,chunk,60000);
    }
    const stats = await env.cache.stats("index:");
    if (stats.bytes < 10485760) throw Error("short cache");
    return [{id:"all",title:"All",itemCount:stats.count},{id:"other",title:"Other"}];
  },
  list:async()=>({items:[]}),
  search:async()=>({items:Array.from({length:10},(_,i)=>({
    id:"s"+(10-i),title:"Season",kind:"series",groupKey:"a",seasonNumber:10-i
  })),meta:{indexedCount:10,totalCount:12,indexing:true,degraded:false}}),
  detail:async()=>({id:"s1",title:"First",nextItemId:{kind:"episode",id:"s2e1"}}),
  play:async()=>({sources:[]})
});
"#;
    let manifest = AssetManifest {
        asset_id: "cs-seasons".into(), schema: 2, revision: 1,
        definition_id: "test.seasons".into(),
        permissions: store::Permissions { capabilities: vec!["storage".into()], ..Default::default() },
        ..Default::default()
    };
    write_asset(data, "seasons", &manifest, script, &InstanceState::default());
    let mut source = CustomSource::new(&asset_config(data, "seasons", "cs-seasons"));
    source.login().unwrap();
    let path = store::state_path(data, "seasons");
    let before = std::fs::read(&path).unwrap();
    let libs = source.libraries().unwrap();
    assert_eq!(libs[0].item_count, Some(10));
    assert_eq!(libs[1].item_count, None);
    assert_eq!(std::fs::read(path).unwrap(), before);
    let export = api::call("exportCustomSources", &json!({
        "dataDir":data,"sources":[{"id":"seasons","name":"Seasons","base":"cs-seasons"}]
    }).to_string(), None).unwrap();
    let state = &export["items"][0]["data"]["state"];
    assert!(state.is_object() && state.get("cache").is_none());
    assert!(!export.to_string().contains("local-only-marker"));
    let result = source.search_library(&libs[0].id, "Season", 1, 20, &ListQuery::default()).unwrap();
    assert_eq!(result.items.iter().map(|i| i.season_number.unwrap()).collect::<Vec<_>>(), (1..=10).collect::<Vec<_>>());
    assert_eq!(result.meta.unwrap().indexed_count, Some(10));
    let next = source.detail(&result.items[0].id).unwrap().next_item_id.unwrap();
    assert!(codec::decode(&next).unwrap().1.iter().any(|id| id == "s2e1"));
}

#[test]
fn custom_sync_export_apply_roundtrip_and_deletes() {
    let from = tempfile::tempdir().unwrap();
    let from_dir = from.path().to_string_lossy().to_string();
    let to = tempfile::tempdir().unwrap();
    let to_dir = to.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "asset-sync".into(),
        format: "dvplayer".into(),
        display_name: "同步合成源".into(),
        version: "1.0.0".into(),
        definition_id: "dvplayer.test.unified".into(),
        schema: 1,
        revision: 1,
        permissions: crate::custom::store::Permissions {
            domains: vec!["example.com".into()],
            capabilities: vec!["http".into()],
            unsupported: vec![],
            http: false,
            ..Default::default()
        },
        allowed_hosts: vec!["example.com".into()],
        source_url: "https://example.com/subscribe".into(),
        icon_png: Some("aWNvbg==".into()),
        ..AssetManifest::default()
    };
    let mut state = InstanceState::default();
    state.settings.insert("site".into(), json!("https://example.com"));
    state.allow_http_confirmed = true;
    state.store.insert("token".into(), "kept-私密值".into());
    state.favorites.push("series:1".into());
    state.records.push(crate::models::PlayRecord {
        item_id: codec::encode("i", &["series:1".into()]),
        title: "同步记录".into(),
        source_id: "sync1".into(),
        position_seconds: 42,
        ..Default::default()
    });
    write_asset(&from_dir, "sync1", &manifest, UNIFIED_TEST_SCRIPT.as_bytes(), &state);

    let exported = api::call(
        "exportCustomSources",
        &json!({
            "dataDir": from_dir,
            "sources": [{ "id": "sync1", "name": "同步源", "base": "asset-sync" }],
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(exported["items"].as_array().unwrap().len(), 1);
    assert_eq!(exported["items"][0]["id"], "sync1");
    assert_eq!(exported["items"][0]["data"]["name"], "同步源");
    assert_eq!(exported["items"][0]["data"]["assetId"], "asset-sync");
    assert_eq!(exported["items"][0]["data"]["manifest"]["sourceUrl"], "https://example.com/subscribe");
    assert_eq!(exported["items"][0]["data"]["state"]["store"]["token"], "kept-私密值");

    let applied = api::call(
        "applyCustomSources",
        &json!({
            "dataDir": to_dir,
            "localIds": [],
            "items": exported["items"],
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(applied["removed"].as_array().unwrap().len(), 0);
    assert_eq!(applied["skipped"].as_array().unwrap().len(), 0);
    assert_eq!(applied["sources"][0]["id"], "sync1");
    assert_eq!(applied["sources"][0]["kind"], "custom");
    assert_eq!(applied["sources"][0]["base"], "asset-sync");
    assert_eq!(applied["sources"][0]["dataDir"], to_dir);
    assert!(store::has_asset(&to_dir, "asset-sync"));
    assert_eq!(store::read_package(&to_dir, "asset-sync").unwrap(), UNIFIED_TEST_SCRIPT.as_bytes());
    let restored_manifest = store::read_manifest(&to_dir, "asset-sync").unwrap();
    assert_eq!(restored_manifest.source_url, "https://example.com/subscribe");
    assert!(restored_manifest.allowed_hosts.iter().any(|host| host == "example.com"));
    assert!(restored_manifest.allowed_hosts.iter().any(|host| host == "demo.example.com"));
    assert!(restored_manifest.permissions.capabilities.iter().any(|capability| capability == "html"));
    let restored = store::load_state(&to_dir, "sync1").unwrap();
    assert_eq!(restored.settings["site"], json!("https://example.com"));
    assert_eq!(restored.store["token"], "kept-私密值");
    assert_eq!(restored.favorites, vec!["series:1".to_string()]);
    assert_eq!(restored.records[0].position_seconds, 42);

    // A malformed item is skipped without overwriting the existing instance.
    let bad = api::call(
        "applyCustomSources",
        &json!({
            "dataDir": to_dir,
            "localIds": ["sync1"],
            "items": [
                { "id": "sync1", "data": { "name": "坏数据", "assetId": "asset-sync",
                    "manifest": manifest, "packageBase64": "", "state": {} } }
            ],
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(bad["sources"].as_array().unwrap().len(), 0);
    assert_eq!(bad["skipped"].as_array().unwrap().len(), 1);
    assert!(store::has_asset(&to_dir, "asset-sync"));

    let removed = api::call(
        "applyCustomSources",
        &json!({ "dataDir": to_dir, "localIds": ["sync1"], "items": [] }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(removed["removed"], json!(["sync1"]));
    assert!(!store::has_asset(&to_dir, "asset-sync"));
    assert!(store::instance_asset_id(&to_dir, "sync1").is_none());
}

#[test]
fn sync_strict_apply_rejects_whole_batch_before_any_write() {
    let to = tempfile::tempdir().unwrap();
    let to_dir = to.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "asset-strict".into(),
        format: "dvplayer".into(),
        display_name: "严格源".into(),
        version: "1.0.0".into(),
        definition_id: "dvplayer.test.unified".into(),
        schema: 1,
        revision: 1,
        fingerprint: store::sha256_hex(UNIFIED_TEST_SCRIPT.as_bytes()),
        ..AssetManifest::default()
    };
    let good = json!({
        "id": "good",
        "data": {
            "name": "好源", "assetId": "asset-strict", "manifest": manifest,
            "packageBase64": b64(UNIFIED_TEST_SCRIPT.as_bytes()), "state": {},
        }
    });
    // 空内容包：非严格模式按坏条目跳过，严格模式必须整批拒绝。
    let bad = json!({
        "id": "bad",
        "data": { "name": "坏源", "assetId": "asset-bad", "manifest": manifest, "packageBase64": "", "state": {} }
    });

    let err = api::call(
        "applyCustomSources",
        &json!({
            "dataDir": to_dir,
            "localIds": [],
            "items": [good.clone(), bad.clone()],
            "strict": true,
        })
        .to_string(),
        None,
    )
    .expect_err("严格模式必须拒绝含坏条目的批次");
    assert!(format!("{err:?}").contains("INVALID_PACKAGE"), "unexpected error: {err:?}");
    assert!(!store::has_asset(&to_dir, "asset-strict"));
    assert!(!store::has_asset(&to_dir, "asset-bad"));
    assert!(store::instance_asset_id(&to_dir, "good").is_none());

    let applied = api::call(
        "applyCustomSources",
        &json!({
            "dataDir": to_dir,
            "localIds": [],
            "items": [good, bad],
        })
        .to_string(),
        None,
    )
    .unwrap();
    assert_eq!(applied["sources"].as_array().unwrap().len(), 1);
    assert_eq!(applied["sources"][0]["id"], "good");
    assert_eq!(applied["skipped"].as_array().unwrap().len(), 1);
    assert!(store::has_asset(&to_dir, "asset-strict"));
}

#[test]
fn sync_strict_encrypted_package_without_key_reports_key_required() {
    let to = tempfile::tempdir().unwrap();
    let to_dir = to.path().to_string_lossy().to_string();
    let key_b64 = crypto::generate_key_b64().unwrap();
    let key = crypto::parse_key(&key_b64).unwrap();
    let script = UNIFIED_TEST_SCRIPT.as_bytes();
    let package = crypto::seal_container_v3(
        script,
        FormatCode::DvPlayerJs,
        b"",
        &key,
        Some([9u8; crypto::NONCE_LEN]),
    )
    .unwrap();
    let manifest = AssetManifest {
        asset_id: "asset-secret".into(),
        format: "dvplayer".into(),
        display_name: "私密源".into(),
        version: "1.0.0".into(),
        definition_id: "dvplayer.test.unified".into(),
        schema: 1,
        revision: 1,
        encrypted: true,
        container_version: 3,
        fingerprint: store::sha256_hex(script),
        ..AssetManifest::default()
    };
    let items = json!([{
        "id": "secret1",
        "data": {
            "name": "私密源", "assetId": "asset-secret", "manifest": manifest,
            "packageBase64": b64(&package), "state": {},
        }
    }]);
    let err = api::call(
        "applyCustomSources",
        &json!({ "dataDir": to_dir, "localIds": [], "items": items, "strict": true }).to_string(),
        None,
    )
    .expect_err("没有密钥时严格恢复必须拒绝");
    assert!(
        matches!(&err, crate::error::MediaError::Custom { code, .. } if code == "KEY_REQUIRED"),
        "unexpected error: {err:?}"
    );
    assert!(!store::has_asset(&to_dir, "asset-secret"));
    assert!(store::instance_asset_id(&to_dir, "secret1").is_none());

    let applied = api::call(
        "applyCustomSources",
        &json!({ "dataDir": to_dir, "localIds": [], "items": items, "strict": true }).to_string(),
        Some(&key_b64),
    )
    .unwrap();
    assert_eq!(applied["sources"][0]["id"], "secret1");
    assert!(store::has_asset(&to_dir, "asset-secret"));
}

#[test]
fn sync_validation_accepts_legacy_non_dvplayer_manifests_and_preserves_host_grants() {
    let from = tempfile::tempdir().unwrap();
    let from_dir = from.path().to_string_lossy().to_string();
    let to = tempfile::tempdir().unwrap();
    let to_dir = to.path().to_string_lossy().to_string();

    let tv_package = json!({
        "sites": [
            { "key": "s1", "name": "Enabled", "type": 1,
              "api": "https://enabled.example.com/api.php", "searchable": 1, "quickSearch": 1 },
            { "key": "s2", "name": "Disabled", "type": 1,
              "api": "https://disabled.example.com/api.php", "searchable": 1, "quickSearch": 1 }
        ]
    })
    .to_string()
    .into_bytes();
    let tv_manifest = AssetManifest {
        asset_id: "legacy-tv".into(),
        format: "tvbox".into(),
        display_name: "Legacy TV".into(),
        allowed_hosts: vec!["enabled.example.com".into()],
        permissions: crate::custom::store::Permissions {
            domains: vec!["enabled.example.com".into()],
            ..Default::default()
        },
        ..Default::default()
    };
    let mut tv_state = InstanceState::default();
    tv_state.enabled_sites = vec!["s1".into()];
    write_asset(&from_dir, "tv1", &tv_manifest, &tv_package, &tv_state);

    let live_package = b"#EXTM3U\n#EXTINF:-1,One\nhttps://cdn.example.com/one.m3u8\n".to_vec();
    let live_manifest = AssetManifest {
        asset_id: "legacy-live".into(),
        format: "playlist".into(),
        display_name: "Legacy Live".into(),
        source_url: "https://example.com/list.m3u".into(),
        allowed_hosts: vec!["cdn.example.com".into()],
        permissions: crate::custom::store::Permissions {
            domains: vec!["cdn.example.com".into()],
            ..Default::default()
        },
        ..Default::default()
    };
    write_asset(&from_dir, "live1", &live_manifest, &live_package, &InstanceState::default());

    let exported = api::call(
        "exportCustomSources",
        &json!({
            "dataDir": from_dir,
            "sources": [
                { "id": "tv1", "name": "Legacy TV", "base": "legacy-tv" },
                { "id": "live1", "name": "Legacy Live", "base": "legacy-live" }
            ],
        })
        .to_string(),
        None,
    )
    .unwrap();
    let mut items = exported["items"].as_array().unwrap().clone();
    for item in &mut items {
        let manifest = item["data"]["manifest"].as_object_mut().unwrap();
        manifest.remove("schema");
        manifest.remove("revision");
    }

    let applied = api::call(
        "applyCustomSources",
        &json!({ "dataDir": to_dir, "localIds": [], "items": Value::Array(items) }).to_string(),
        None,
    )
    .unwrap();
    assert!(applied["skipped"].as_array().unwrap().is_empty(), "{applied}");
    assert_eq!(applied["sources"].as_array().unwrap().len(), 2);

    let tv = store::read_manifest(&to_dir, "legacy-tv").unwrap();
    assert_eq!(tv.format, "tvbox");
    assert!(tv.allowed_hosts.iter().any(|host| host == "enabled.example.com"));
    assert!(!tv.allowed_hosts.iter().any(|host| host == "disabled.example.com"));
    let live = store::read_manifest(&to_dir, "legacy-live").unwrap();
    assert_eq!(live.format, "playlist");
}

// —— 观看记录删除回归（hub 全链路） ——

/// 读 FFI 返回的 JSON 外壳并释放字符串。
fn ffi_json(text: *mut std::os::raw::c_char) -> Value {
    assert!(!text.is_null(), "FFI 返回了空指针");
    let parsed = unsafe { std::ffi::CStr::from_ptr(text) }
        .to_str()
        .expect("FFI 返回必须是 UTF-8")
        .to_owned();
    crate::ffi::dv_string_free(text);
    serde_json::from_str(&parsed).expect("FFI 返回必须是合法 JSON")
}

/// 走客户端同一条导入链（preview → probe → confirm）造一个测试资产。
fn create_asset(data_dir: &str, source_id: &str, script: &str) -> String {
    let preview = api::call(
        "preview",
        &json!({
            "dataDir": data_dir,
            "source": "file",
            "name": "测试源.js",
            "contentBase64": b64(script.as_bytes()),
        })
        .to_string(),
        None,
    )
    .unwrap();
    let staging = preview["stagingId"].as_str().unwrap().to_string();
    let probed = api::call(
        "probe",
        &json!({ "dataDir": data_dir, "stagingId": staging }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(probed["script"]["ok"], true, "脚本自检失败：{probed}");
    let confirmed = api::call(
        "confirm",
        &json!({
            "dataDir": data_dir,
            "stagingId": staging,
            "sourceId": source_id,
            "name": "测试源",
            "settings": { "site": "https://demo.example.com/" },
        })
        .to_string(),
        None,
    )
    .unwrap();
    confirmed["assetId"].as_str().unwrap().to_string()
}

/// 建 hub、挂源，返回句柄；调用方负责 `dv_hub_free`。
fn hub_with_custom_source(data_dir: &str, source_id: &str, asset_id: &str) -> *mut crate::ffi::HubHandle {
    let hub = crate::ffi::dv_hub_new();
    assert!(!hub.is_null());
    let config = json!({
        "id": source_id,
        "name": "测试源",
        "kind": "custom",
        "base": asset_id,
        "dataDir": data_dir,
    });
    let config_text = std::ffi::CString::new(config.to_string()).unwrap();
    let added = ffi_json(crate::ffi::dv_hub_add(hub, config_text.as_ptr()));
    assert_eq!(added["ok"], true, "挂源失败：{added}");
    hub
}

fn hub_records(hub: *mut crate::ffi::HubHandle) -> Vec<Value> {
    let value = ffi_json(crate::ffi::dv_hub_records(hub));
    assert_eq!(value["ok"], true, "取记录失败：{value}");
    value["data"].as_array().cloned().unwrap_or_default()
}

/// 单线路：报进度 → 删记录 → 再取列表，记录必须真的消失。
#[test]
fn hub_remove_record_stays_removed() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let asset_id = create_asset(&data_dir, "s1", UNIFIED_TEST_SCRIPT);
    let hub = hub_with_custom_source(&data_dir, "s1", &asset_id);

    let item = codec::encode("i", &["epA1".into()]);
    let qualified = format!("s1:{item}");
    let item_text = std::ffi::CString::new(qualified.clone()).unwrap();

    let reported = ffi_json(crate::ffi::dv_hub_report_progress(hub, item_text.as_ptr(), 30, 120));
    assert_eq!(reported["ok"], true, "报进度失败：{reported}");
    assert!(
        hub_records(hub).iter().any(|r| r["itemId"] == qualified),
        "报进度之后列表里应当有这条记录"
    );

    let removed = ffi_json(crate::ffi::dv_hub_remove_record(hub, item_text.as_ptr()));
    assert_eq!(removed["ok"], true, "删除失败：{removed}");

    let records = hub_records(hub);
    assert!(
        !records.iter().any(|r| r["itemId"] == qualified),
        "删除之后记录不应还在列表里（被统一观看记录合并顶回来）：{records:?}"
    );

    crate::ffi::dv_hub_free(hub);
}

/// v2 多线路：按非默认线路播放时进度挂在带线路后缀的 ID 上，
/// 源记录却按播放单元（去后缀）存。删除源记录后，统一观看记录里
/// 那条带后缀的进度事件不能被合并回列表。
#[test]
fn hub_remove_record_after_line_play_stays_removed() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let asset_id = create_asset(&data_dir, "s1", MULTILINE_V2_SCRIPT);
    let hub = hub_with_custom_source(&data_dir, "s1", &asset_id);

    // v2 ID 编进对象类型：~i.[raw, kind]。
    let item = codec::encode("i", &["m1".into(), "movie".into()]);
    let play_unit = format!("s1:{item}");
    // 客户端选第二条线路时用 `!<编码>` 后缀区分播放单元（remember_lines 同口径）。
    let line_suffix = codec::encode("r", &["lineB".into()]);
    let line_id = format!("{item}!{line_suffix}");
    let qualified_line = format!("s1:{line_id}");

    // 起播解析一次：多线路会缓存线路行（和详情页拿「版本」同一路径）。
    let play_text = std::ffi::CString::new(play_unit.clone()).unwrap();
    let played = ffi_json(crate::ffi::dv_hub_play_source(hub, play_text.as_ptr()));
    assert_eq!(played["ok"], true, "取播放源失败：{played}");

    // 播放器按选中的线路 ID 报进度。
    let line_text = std::ffi::CString::new(qualified_line.clone()).unwrap();
    let reported = ffi_json(crate::ffi::dv_hub_report_progress(hub, line_text.as_ptr(), 30, 120));
    assert_eq!(reported["ok"], true, "报进度失败：{reported}");

    let records = hub_records(hub);
    assert!(
        records.iter().any(|r| r["itemId"] == play_unit),
        "报进度之后列表里应当有这条记录：{records:?}"
    );

    // 记录页删的是列表里那条（播放单元 ID，不带线路后缀）。
    let removed = ffi_json(crate::ffi::dv_hub_remove_record(hub, play_text.as_ptr()));
    assert_eq!(removed["ok"], true, "删除失败：{removed}");

    let records = hub_records(hub);
    assert!(
        records.is_empty(),
        "删除之后记录不应还在列表里（带线路后缀的进度事件被合并回来了）：{records:?}"
    );

    crate::ffi::dv_hub_free(hub);
}

/// 旧版本客户端写入的带线路后缀进度事件（origin_item_id 含 `!` 后缀）：
/// 读取合并时要归一回播放单元，删除才能把它清干净。
#[test]
fn hub_remove_record_normalizes_legacy_line_event() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let asset_id = create_asset(&data_dir, "s1", MULTILINE_V2_SCRIPT);
    let hub = hub_with_custom_source(&data_dir, "s1", &asset_id);

    let item = codec::encode("i", &["m1".into(), "movie".into()]);
    let line_suffix = codec::encode("r", &["lineB".into()]);
    let suffixed = format!("{item}!{line_suffix}");

    // 模拟旧版本写入：内容身份和条目 id 都带着线路后缀。
    let legacy = crate::sync::watch::WatchUpdate {
        content_key: format!("src:s1:{suffixed}"),
        variant_key: "dur:0".into(),
        position_ms: 30_000,
        duration_ms: 120_000,
        finished: false,
        reset: false,
        origin_source_uid: "s1".into(),
        origin_item_id: suffixed.clone(),
        title: "多线路影片".into(),
        series_title: String::new(),
        season: 0,
        episode: 0,
    };
    let device = crate::sync::watch::device_id(dir.path());
    crate::sync::watch::update(dir.path(), &device, legacy, crate::sync::state::now_ms()).unwrap();

    let records = hub_records(hub);
    assert!(
        records.iter().all(|r| r["itemId"].as_str().is_some_and(|id| !id.contains('!'))),
        "带线路后缀的旧事件合并时应归一回播放单元：{records:?}"
    );
    assert!(
        records.iter().any(|r| r["itemId"] == format!("s1:{item}")),
        "归一后应与播放单元对齐：{records:?}"
    );

    // 删除播放单元记录：reset 事件与归一后的身份同口径，旧事件要被清掉。
    let play_text = std::ffi::CString::new(format!("s1:{item}")).unwrap();
    let removed = ffi_json(crate::ffi::dv_hub_remove_record(hub, play_text.as_ptr()));
    assert_eq!(removed["ok"], true, "删除失败：{removed}");
    assert!(hub_records(hub).is_empty(), "删除旧版本遗留记录后列表应为空");

    crate::ffi::dv_hub_free(hub);
}

/// 删除回归：实例在用（引擎已连接）时 removeInstance 要先关掉本进程引擎，
/// 否则 Windows 上实例目录里的 SQLite 缓存句柄会让 remove_dir_all 删不掉；
/// 删除成功后，残留引擎的收尾落盘也不能把实例目录重建回来。
#[test]
fn remove_instance_closes_live_engine_and_blocks_resurrection() {
    let script = r#"
dvplayer.registerSource({
  schema: 2, id: "dvplayer.test.remove", name: "删除回归", version: "1",
  features: ["libraries"],
  permissions: { domains: [], imageDomains: [], mediaDomains: [], capabilities: [] },
  libraries: async () => [],
  list: async () => ({ items: [] }),
  detail: async () => ({}),
  play: async () => ({ sources: [] })
});
"#;
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let manifest = AssetManifest {
        asset_id: "cs-remove".into(),
        format: "dvplayer".into(),
        display_name: "删除回归".into(),
        version: "1".into(),
        definition_id: "dvplayer.test.remove".into(),
        ..AssetManifest::default()
    };
    let state = InstanceState::default();
    write_asset(&data_dir, "rm1", &manifest, script.as_bytes(), &state);

    let mut source = CustomSource::new(&asset_config(&data_dir, "rm1", "cs-remove"));
    source.login().unwrap();
    let instance_dir = store::instance_dir(&data_dir, "rm1");
    assert!(instance_dir.exists());

    let removed = api::call(
        "removeInstance",
        &json!({ "dataDir": data_dir, "instanceId": "rm1", "assetId": "cs-remove" }).to_string(),
        None,
    )
    .unwrap();
    assert_eq!(removed["removed"], true, "{removed}");
    assert_eq!(removed["assetRemoved"], true, "{removed}");
    assert!(!instance_dir.exists(), "实例目录应已删除");

    // 引擎已关：源不可用，重新登录被删除登记挡住，不再重建实例目录。
    assert!(source.libraries().is_err(), "删除后引擎应已关闭");
    assert!(source.login().is_err(), "已删除实例不应再登录");
    assert!(!instance_dir.exists());

    // 残留引擎的收尾落盘（Drop 里也会走）不重建实例目录。
    drop(source);
    assert!(!instance_dir.exists(), "删除后收尾落盘不应重建实例目录");
}

/// 删除登记单元口径：登记期间落盘不写（不重建实例目录）；撤销（删除失败）
/// 后落盘恢复。
#[test]
fn instance_tombstone_suppresses_flush_until_unmarked() {
    let dir = tempfile::tempdir().unwrap();
    let data_dir = dir.path().to_string_lossy().to_string();
    let mut state = InstanceState::default();
    state.dirty = true;
    let state = Mutex::new(state);
    let instance_dir = store::instance_dir(&data_dir, "tomb1");

    store::mark_instance_deleted(&data_dir, "tomb1");
    store::flush_state(&data_dir, "tomb1", &state).unwrap();
    assert!(!instance_dir.exists(), "登记期间落盘不应重建实例目录");

    store::unmark_instance_deleted(&data_dir, "tomb1");
    store::flush_state(&data_dir, "tomb1", &state).unwrap();
    assert!(instance_dir.exists(), "撤销登记后落盘应恢复");
    assert!(instance_dir.join("state.json").exists());
}
