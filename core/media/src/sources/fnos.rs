use md5::{Digest, Md5};
use reqwest::blocking::Client;
use reqwest::Method;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

use crate::error::{compact_json, percent_decode, percent_encode, ApiEnvelope, MediaError, Result};
use crate::models::{
    Person,
    AudioInfo, MediaInfo, SubtitleInfo, VideoInfo,
    AudioTrack, Genre, HttpHeader, ImageSource, ListQuery, MediaDetail, MediaItem, MediaKind,
    MediaLibrary, Paged, PlayRecord, PlaySource, SubtitleTrack,
};
use crate::sources::{
    auth, job_label, language_label, pick_bool, pick_f64, pick_i32, pick_i64, pick_str, MediaSource,
};

const API_PREFIX: &str = "/v/api/v1";

const SIGN_SALT: &str = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh";
const SIGN_API_KEY: &str = "16CCEB3D-AB42-077D-36A1-F355324E4237";

/// 「不是季」guid 缓存的容量上限：只用于省掉重复探测，到上限整体清空。
const NOT_A_SEASON_CACHE_MAX: usize = 256;
/// 季 guid → 剧集 guid 缓存的容量上限：层级关系不变，会话内一直有效。
const SEASON_SERIES_CACHE_MAX: usize = 256;
/// `/stream` 的轨道/片长/DV 信息按 media_guid 缓存；文件探测结果不会变，
/// 重播 / 切回 / 详情页重开时不必再等一次 `/stream`。
const STREAM_CACHE_MAX: usize = 64;

fn md5_hex(value: &str) -> String {
    let mut hasher = Md5::new();
    hasher.update(value.as_bytes());
    format!("{:x}", hasher.finalize())
}

/// 界面的排序字段 → 飞牛的 `sort_column`。
fn fnos_sort_column(sort: &str) -> Option<&'static str> {
    match sort {
        "name" => Some("sort_title"),
        "added" => Some("create_time"),
        "release" => Some("release_date"),
        "rating" => Some("vote_average"),
        _ => None,
    }
}

/// authx 签名：md5(SALT_path_nonce_ts_bodyHash_APIKEY)
pub fn sign(
    path: &str,
    query: &BTreeMap<String, String>,
    body_json: Option<&str>,
    method: &str,
) -> String {
    let is_get = method.eq_ignore_ascii_case("GET");

    let body_hash = if is_get {
        let q = build_query(query);
        md5_hex(&percent_decode(&q))
    } else {
        md5_hex(body_json.unwrap_or(""))
    };

    let nonce = fastrand_u32(100000..1000000).to_string();
    let timestamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
        .to_string();

    let sign = md5_hex(&format!(
        "{}_{}_{}_{}_{}_{}",
        SIGN_SALT, path, nonce, timestamp, body_hash, SIGN_API_KEY
    ));

    format!("nonce={}&timestamp={}&sign={}", nonce, timestamp, sign)
}

fn build_query(query: &BTreeMap<String, String>) -> String {
    query
        .iter()
        .map(|(k, v)| format!("{}={}", percent_encode(k), percent_encode(v)))
        .collect::<Vec<_>>()
        .join("&")
}

/// 不引入 rand crate 的轻量随机数（签名只要求 nonce 不重复）。
fn fastrand_u32(range: std::ops::Range<u32>) -> u32 {
    use std::cell::Cell;
    use std::time::{SystemTime, UNIX_EPOCH};

    thread_local! {
        static SEED: Cell<u64> = Cell::new(
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos() as u64)
                .unwrap_or(0x9E3779B97F4A7C15)
        );
    }

    SEED.with(|seed| {
        let mut x = seed.get();
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        seed.set(x);
        let span = range.end - range.start;
        range.start + (x % span as u64) as u32
    })
}

/// 飞牛影视适配器。
pub struct FnOsSource {
    pub id: String,
    pub name: String,
    pub base: String,
    username: String,
    password: String,
    /// 凭据（token）与重登收敛状态机：鉴权类错误后重登一次并重试，
    /// 见 [`crate::sources::auth`]。
    auth: auth::Auth,
    http: Client,
    /// 用户设的 HTTP 代理；空表示直连。
    proxy: String,
    /// item_guid → media_guid。`play_source` 时记下，回写进度要用。
    /// 换片源不重启客户端也没关系：缓存没有时现查一次 `play/info`。
    media_cache: std::sync::Mutex<HashMap<String, String>>,
    /// 详情页会同时要「媒体信息」和「播放源」，两者是同一对 `/play/info` + `/stream`。
    /// 缓存最近一次的结果，第二条请求直接复用；同时用 Condvar 做单飞，
    /// 两条并发进来时只让一条真的打服务器。
    play_cache: Mutex<PlayCache>,
    play_idle: Condvar,
    /// media_guid → (`/stream` 应答, 缓存时间)。`/stream` 只描述文件本身
    /// （轨道 / 片长 / DV profile），与续播点无关，可以跨播放长期复用；
    /// `/play/info` 仍按短缓存取，保证 `ts` 是新的。
    stream_cache: Mutex<HashMap<String, (Instant, serde_json::Value)>>,
    /// 季 guid → 剧集 guid。飞牛记录接口只给季，补剧集 id 要逐季查
    /// `/item/<季>`；层级不会变，查过一次就记住，之后不再重复打服务器。
    season_series: Mutex<HashMap<String, String>>,
    /// `/tag/genres` 的 id→名字表缓存：item 详情的 genres 若给 TMDB genre id，
    /// 映射成名字要用它；首次用到时拉一次，之后直接命中。
    genre_names: Mutex<Option<HashMap<i64, String>>>,
    /// 已确认「不是季」的 guid：这些 guid 不再试季集专用接口
    /// `GET /episode/list/<guid>`。只是省请求的优化：条目类型不会变，
    /// 探测结果对整个会话有效；容量上限到就整体清空重新积累。
    not_a_season: Mutex<HashSet<String>>,
}

#[derive(Default)]
struct PlayCache {
    item: String,
    ready: bool,
    info: Option<serde_json::Value>,
    stream: Option<serde_json::Value>,
    at: Option<Instant>,
}

/// 同一部片的播放数据 10 秒内有效：详情页两次调用 + 起播都够用，
/// 又不会把「刚改过音轨」这种状态一直锁住。
const PLAY_CACHE_TTL: Duration = Duration::from_secs(10);
/// `/stream` 的轨道信息按 media_guid 缓存 30 分钟：文件不变，轨道不变。
const STREAM_CACHE_TTL: Duration = Duration::from_secs(30 * 60);

impl FnOsSource {
    pub fn new(
        id: String,
        name: String,
        base: String,
        username: String,
        password: String,
        proxy: String,
    ) -> Self {
        Self {
            id,
            name,
            base: base.trim_end_matches('/').to_string(),
            username,
            password,
            auth: auth::Auth::new(),
            media_cache: Mutex::new(HashMap::new()),
            play_cache: Mutex::new(PlayCache::default()),
            play_idle: Condvar::new(),
            stream_cache: Mutex::new(HashMap::new()),
            season_series: Mutex::new(HashMap::new()),
            genre_names: Mutex::new(None),
            not_a_season: Mutex::new(HashSet::new()),
            http: super::authenticated_http_client(&proxy),
            proxy,
        }
    }

    pub fn login(&mut self) -> Result<()> {
        // 登录流程里的请求遇到鉴权类错误不再触发重登自愈，避免递归。
        let _guard = auth::LoginGuard::enter();
        let token = self.login_token()?;
        self.auth.set(token);
        Ok(())
    }

    /// `POST /login` 换 token：初次登录与鉴权失败后的重登共用。
    fn login_token(&self) -> Result<String> {
        #[derive(Deserialize)]
        struct LoginData {
            #[serde(default)]
            token: String,
        }

        let body = compact_json(&serde_json::json!({
            "username": self.username,
            "password": self.password,
        }))?;

        let env: ApiEnvelope<LoginData> = self.send(Method::POST, "/login", &BTreeMap::new(), Some(&body))?;

        match env.data {
            Some(d) if !d.token.is_empty() => Ok(d.token),
            _ => Err(MediaError::Api {
                code: env.code,
                msg: env.msg.unwrap_or_else(|| "login failed".into()),
            }),
        }
    }

    /// 401 / -2 自愈用的重登：重新 `POST /login` 换 token。
    fn relogin(&self) -> Result<String> {
        self.login_token()
    }

    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        #[derive(Deserialize)]
        struct LibraryDto {
            #[serde(default)]
            guid: String,
            #[serde(default)]
            title: String,
            #[serde(default)]
            poster: Option<String>,
            #[serde(default)]
            posters: Option<Vec<String>>,
            #[serde(default)]
            category: Option<String>,
        }

        let env: ApiEnvelope<Option<Vec<LibraryDto>>> =
            self.send(Method::GET, "/mediadb/list", &BTreeMap::new(), None)?;

        // 空库时飞牛给 `data: null`，不能当成解析失败。
        let list = env.data.flatten().unwrap_or_default();

        Ok(list
            .into_iter()
            .map(|l| MediaLibrary {
                id: l.guid,
                title: l.title,
                source_id: self.id.clone(),
                poster_path: l.poster.or_else(|| l.posters.and_then(|p| p.into_iter().next())),
                item_count: None,
                category: l.category.unwrap_or_default(),
            })
            .collect())
    }

    /// 库统计：`/item/list` 按类型取总数，电影 / 剧集各一次请求。
    pub fn counts(&self) -> Result<crate::stats::SourceCounts> {
        let movies = self.count_items("Movie")?;
        let series = self.count_items("TV")?;
        Ok(crate::stats::SourceCounts::new(Some(movies), Some(series)))
    }

    fn count_items(&self, kind: &str) -> Result<u64> {
        #[derive(Deserialize)]
        struct ListDto {
            #[serde(default)]
            total: i64,
        }

        // 不带 ancestor_guid：飞牛的 /item/list 不认 guid，返回全站列表；
        // tags.type 把范围收在电影 / 剧集，page_size=1 只要 total。
        let body = compact_json(&serde_json::json!({
            "page": 1,
            "page_size": 1,
            "tags": { "type": [kind] },
        }))?;
        let env: ApiEnvelope<ListDto> = self.send_with_timeout(
            Method::POST,
            "/item/list",
            &BTreeMap::new(),
            Some(&body),
            Some(crate::stats::FETCH_TIMEOUT),
        )?;
        let data = env.data.ok_or_else(|| MediaError::Api {
            code: env.code,
            msg: env.msg.unwrap_or_else(|| "no data".into()),
        })?;
        Ok(data.total.max(0) as u64)
    }

    pub fn items(
        &self,
        library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        // 实测 fnOS 0.9.8 / mediasrv 0.8.43、0.8.45 的 `/item/list` 不认 `guid`：
        // 传库 guid、随机 guid、不带 guid 都返回同一个全站列表，多库时每张卡片
        // 数据完全一样。认的是 `ancestor_guid`（库内全部子孙）。更老的固件可能
        // 反过来只认 `guid`，两个都带上。
        self.list_items("ancestor_guid", library_id, page, page_size, query)
    }

    pub fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        // 「取季下的集」优先走季集专用接口：一次请求拿全整季，比通用
        // `/item/list` 逐页快一个量级（网页端用的就是它）。非季条目
        // （剧集 / 目录）或老固件没有这个端点时回退通用路径；专用接口
        // 一次返回全量，所以只在第一页尝试，后面的页仍走通用分页。
        if page <= 1 && !self.is_known_not_season(parent_id) {
            match self.season_episodes(parent_id) {
                Ok(Some(paged)) => {
                    return Ok(Paged {
                        page_size,
                        ..paged
                    });
                }
                // 明确「不是季 / 端点不支持」：记下来，这个 guid 不再探测。
                Ok(None) => self.mark_not_a_season(parent_id),
                // 业务错误（老固件 404、非零 code、响应解析不了）同样是
                // 明确信号；传输层错误可能是瞬时的，不进缓存。
                Err(err) => {
                    if matches!(err, MediaError::Api { .. }) {
                        self.mark_not_a_season(parent_id);
                    }
                }
            }
        }
        self.list_items("parent_guid", parent_id, page, page_size, query)
    }

    /// 季集专用接口：`GET /v/api/v1/episode/list/<季guid>`，一次返回整季
    /// 全部集（字段与 `/item/list` 的条目大致同构，直接复用 [`ItemDto`]
    /// 与 [`Self::map_item`]，watched / ts / 集号等都不丢）。
    ///
    /// 以下情况返回 `Ok(None)`，由调用方回退通用路径：
    /// - 空列表： genuinely 没集的季通用路径也是空，回退无副作用；
    /// - 形状不对：返回的不是「全部属于这一季的集」（例如给剧集 guid 时
    ///   某些版本会回整部剧的集），此时用专用结果会把季列表错换成集列表。
    /// 端点不存在（404）或 code 非零时 [`Self::send`] 直接给 `Err`。
    fn season_episodes(&self, season_guid: &str) -> Result<Option<Paged<MediaItem>>> {
        let path = format!("/episode/list/{season_guid}");
        // data 的形状以实测为准（直接是数组）；也兼容 `{list: [...]}` 这种
        // 包一层的形态，两种都解不出数组就当不支持。
        let env: ApiEnvelope<serde_json::Value> =
            self.send(Method::GET, &path, &BTreeMap::new(), None)?;

        let raw = match env.data {
            Some(serde_json::Value::Array(list)) => list,
            Some(other) => other
                .get("list")
                .and_then(|v| v.as_array())
                .cloned()
                .unwrap_or_default(),
            None => Vec::new(),
        };
        let list: Vec<ItemDto> = raw
            .iter()
            .filter_map(|v| serde_json::from_value(v.clone()).ok())
            .collect();
        if !season_list_consistent(&list, season_guid) {
            return Ok(None);
        }

        // 专用接口一次全量：total 用响应条数（响应没有服务端 total 字段）。
        // page / page_size 由调用方在 `children` 里补成请求值。
        Ok(Some(Paged {
            total: list.len() as i64,
            items: list.into_iter().map(|d| self.map_item(d)).collect(),
            page: 1,
            page_size: 0,
            has_more: None, next_cursor: None, meta: None,
        }))
    }

    fn is_known_not_season(&self, guid: &str) -> bool {
        self.not_a_season
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .contains(guid)
    }

    fn mark_not_a_season(&self, guid: &str) {
        let mut set = self
            .not_a_season
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if set.len() >= NOT_A_SEASON_CACHE_MAX {
            set.clear();
        }
        set.insert(guid.to_string());
    }

    /// 这个库里实际出现过的风格（`/tag/list` 给 id，`/tag/genres` 给名字）。
    pub fn genres(&self, scope_id: &str) -> Result<Vec<Genre>> {
        #[derive(Deserialize)]
        struct GenreDto {
            id: i64,
            value: String,
        }

        #[derive(Deserialize)]
        struct TagListDto {
            #[serde(default)]
            genres: Option<Vec<i64>>,
        }

        let all: ApiEnvelope<Option<Vec<GenreDto>>> =
            self.send(Method::GET, "/tag/genres", &BTreeMap::new(), None)?;

        let mut params = BTreeMap::new();
        params.insert("guid".to_string(), scope_id.to_string());
        let list: ApiEnvelope<TagListDto> = self.send(Method::GET, "/tag/list", &params, None)?;

        let names: std::collections::HashMap<i64, String> = all
            .data
            .flatten()
            .unwrap_or_default()
            .into_iter()
            .map(|g| (g.id, g.value))
            .collect();

        let Some(tags) = list.data else {
            return Ok(Vec::new());
        };

        Ok(tags
            .genres
            .unwrap_or_default()
            .into_iter()
            .filter_map(|id| {
                names.get(&id).map(|title| Genre {
                    id: id.to_string(),
                    title: title.clone(),
                })
            })
            .collect())
    }

    /// `/tag/genres` 的 id→名字表（TMDB 英文名），源内缓存；拉不到给空表。
    fn genre_name_map(&self) -> HashMap<i64, String> {
        {
            let cached = self
                .genre_names
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(map) = cached.as_ref() {
                return map.clone();
            }
        }
        #[derive(Deserialize)]
        struct GenreDto {
            id: i64,
            value: String,
        }
        let all = match self
            .send::<Option<Vec<GenreDto>>>(Method::GET, "/tag/genres", &BTreeMap::new(), None)
        {
            Ok(env) => env,
            // 拉取失败不写源内缓存：瞬时网络故障不该让整个会话 id 都映射不
            // 出名字，下次用到再试。
            Err(_) => return HashMap::new(),
        };
        let Some(Some(list)) = all.data else {
            return HashMap::new();
        };
        let map: HashMap<i64, String> = list
            .into_iter()
            .map(|g| (g.id, g.value))
            .collect();
        *self
            .genre_names
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(map.clone());
        map
    }

    /// item 详情的 genres 两种形态都认：字符串名字数组直接用；TMDB genre id
    /// 数字数组按 `/tag/genres` 映射成名字。字段缺失或解析不出就是空——不造假数据。
    fn detail_genres(&self, raw: Option<&serde_json::Value>) -> Vec<String> {
        let Some(serde_json::Value::Array(items)) = raw else {
            return Vec::new();
        };
        let mut names = Vec::new();
        let mut ids = Vec::new();
        for item in items {
            if let Some(s) = item.as_str().filter(|s| !s.is_empty()) {
                names.push(s.to_string());
            } else if let Some(id) = item.as_i64() {
                ids.push(id);
            }
        }
        if !ids.is_empty() {
            let map = self.genre_name_map();
            names.extend(ids.iter().filter_map(|id| map.get(id)).cloned());
        }
        names
    }

    fn list_items(
        &self,
        key: &str,
        id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        #[derive(Deserialize)]
        struct ListDto {
            #[serde(default)]
            total: i64,
            #[serde(default)]
            list: Option<Vec<ItemDto>>,
        }

        let mut body = serde_json::Map::new();
        body.insert(key.into(), serde_json::Value::String(id.into()));
        // `ancestor_guid` 会连子孙一起列出来（含季 / 集），必须按类型收窄；
        // 旧版服务器不认 ancestor_guid，靠 guid 兜底。
        let subtree = key == "ancestor_guid";
        if subtree {
            body.insert("guid".into(), serde_json::Value::String(id.into()));
        }
        body.insert("page".into(), serde_json::Value::from(page));
        body.insert("page_size".into(), serde_json::Value::from(page_size));

        // 类型过滤：界面的「剧集 / 电影 / 文件夹」。库首页不选类型时只列顶层条目，
        // 不加这一条会把每一集都铺进网格。
        let mut types: Vec<&str> = match query.kinds.as_slice() {
            [] => Vec::new(),
            kinds => kinds
                .iter()
                .flat_map(|kind| match kind.as_str() {
                    "tv" => vec!["TV"],
                    "movie" => vec!["Movie"],
                    "folder" => vec!["Directory"],
                    _ => Vec::new(),
                })
                .collect(),
        };
        if subtree && types.is_empty() {
            types = vec!["Movie", "TV", "Directory"];
        }

        // 风格是 TMDB genre id，接口要数字，传不进去就不带这个条件。
        let genre = query.genre.as_deref().and_then(|g| g.parse::<i64>().ok());

        if !types.is_empty() || genre.is_some() {
            let mut tags = serde_json::Map::new();
            if !types.is_empty() {
                tags.insert("type".into(), serde_json::json!(types));
            }
            if let Some(id) = genre {
                tags.insert("genres".into(), serde_json::Value::from(id));
            }
            body.insert("tags".into(), serde_json::Value::Object(tags));
        }

        if let Some(column) = query.sort.as_deref().and_then(fnos_sort_column) {
            body.insert("sort_column".into(), serde_json::Value::from(column));
            body.insert(
                "sort_type".into(),
                serde_json::Value::from(if query.descending { "DESC" } else { "ASC" }),
            );
        }

        let body = compact_json(&body)?;

        let env: ApiEnvelope<ListDto> =
            self.send(Method::POST, "/item/list", &BTreeMap::new(), Some(&body))?;

        let data = env.data.ok_or_else(|| MediaError::Api {
            code: env.code,
            msg: env.msg.unwrap_or_else(|| "no data".into()),
        })?;

        Ok(Paged {
            total: data.total,
            items: data
                .list
                .unwrap_or_default()
                .into_iter()
                .map(|d| self.map_item(d))
                .collect(),
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    /// 飞牛的搜索接口：`GET /v/api/v1/search/list?q=<关键词>`，返回平铺的条目。
    pub fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }

        let mut params = BTreeMap::new();
        params.insert("q".to_string(), q.to_string());

        let env: ApiEnvelope<Option<Vec<ItemDto>>> =
            self.send(Method::GET, "/search/list", &params, None)?;

        Ok(env
            .data
            .flatten()
            .unwrap_or_default()
            .into_iter()
            .map(|d| self.map_item(d))
            .collect())
    }

    pub fn records(&self) -> Result<Vec<PlayRecord>> {
        let env: ApiEnvelope<Option<Vec<ItemDto>>> =
            self.send(Method::GET, "/play/list", &BTreeMap::new(), None)?;

        let list = env.data.flatten().unwrap_or_default();

        // 飞牛只有 `parent_guid`（季 id）。按季去重查一次 `/item/<季>` 拿它的
        // `parent_guid`（= 剧集 id）。查询失败就留空，两端还有上溯兜底。
        // 层级关系不会变：查过的季→剧缓存起来，下次起播 / 回首页不再重复问；
        // 新季最多 4 路并发（与 hub 逐源收集同口径，避免一窝蜂打服务器）。
        let mut seen_seasons: HashSet<String> = HashSet::new();
        let seasons: Vec<String> = list
            .iter()
            .filter_map(|d| d.parent_guid.clone().filter(|s| !s.is_empty()))
            .filter(|season| seen_seasons.insert(season.clone()))
            .collect();
        let mut season_to_series: HashMap<String, String> = HashMap::new();
        let mut missing_seasons: Vec<String> = Vec::new();
        for season in seasons {
            match self.cached_series_for_season(&season) {
                Some(series) => {
                    season_to_series.insert(season, series);
                }
                None => missing_seasons.push(season),
            }
        }
        let gate = crate::ffi::Gate::new(4);
        let fetched: Vec<(String, Option<String>)> = if missing_seasons.is_empty() {
            Vec::new()
        } else {
            std::thread::scope(|scope| {
                let handles: Vec<_> = missing_seasons
                    .iter()
                    .map(|season| {
                        let gate = &gate;
                        scope.spawn(move || {
                            let _permit = gate.enter();
                            let path = format!("/item/{season}");
                            let series = self
                                .send::<serde_json::Value>(
                                    Method::GET,
                                    &path,
                                    &BTreeMap::new(),
                                    None,
                                )
                                .ok()
                                .and_then(|env| {
                                    env.data
                                        .as_ref()
                                        .and_then(|d| d.get("parent_guid"))
                                        .and_then(|v| v.as_str())
                                        .filter(|s| !s.is_empty() && *s != season)
                                        .map(str::to_string)
                                });
                            (season.clone(), series)
                        })
                    })
                    .collect();
                handles
                    .into_iter()
                    .filter_map(|handle| handle.join().ok())
                    .collect()
            })
        };
        for (season, series) in fetched {
            if let Some(series) = series {
                self.remember_season_series(&season, &series);
                season_to_series.insert(season, series);
            }
        }

        Ok(list
            .into_iter()
            .map(|d| {
                let duration = d.duration.unwrap_or(0).max(0) as u64;
                let parent_id = d.parent_guid.filter(|s| !s.is_empty());
                PlayRecord {
                    item_id: d.guid,
                    title: d.title.clone(),
                    source_id: self.id.clone(),
                    series_title: d.tv_title.clone().filter(|s| !s.is_empty()).or_else(|| {
                        if parse_episode_number(&d.title).is_some() {
                            d.parent_title.clone().filter(|s| !s.is_empty())
                        } else {
                            None
                        }
                    }),
                    series_id: parent_id
                        .as_ref()
                        .and_then(|p| season_to_series.get(p).cloned()),
                    parent_id,
                    season_number: d.season_number.filter(|v| *v > 0),
                    episode_number: d
                        .episode_number
                        .filter(|v| *v > 0)
                        .or_else(|| parse_episode_number(&d.title)),
                    poster_path: d.poster.or_else(|| d.poster_list.and_then(|p| p.into_iter().next())),
                    backdrop_path: None,
                    // 飞牛把「看到第几秒」放在 ts，watched 只表示是否看完。
                    position_seconds: d.ts.unwrap_or(0).max(0) as u64,
                    duration_seconds: duration,
                    last_played: d.watched_ts.filter(|v| *v > 0),
                }
            })
            .collect())
    }

    /// 回写进度。飞牛的格式是 `POST /play/record {item_guid, media_guid, ts}`，
    /// 其中 `ts` 就是「看到第几秒」（和 `play/list` 里读出来的是同一个字段）。
    ///
    /// `duration` 目前用不上（服务端自己知道片长），保留参数是为了让 C ABI
    /// 对 Emby / Jellyfin 也够用——它们上报要带 `RunTimeTicks`。
    /// 收藏 / 取消收藏。飞牛的 body 固定是 `{"item_guid": ...}`。
    pub fn set_favorite(&self, item_id: &str, favorite: bool) -> Result<()> {
        let method = if favorite { Method::PUT } else { Method::DELETE };
        self.write_ok(method, "/item/favorite", item_id)
    }

    /// 收藏列表：`POST /favorite/list`，返回结构和 `item/list` 一样。
    pub fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        #[derive(Deserialize)]
        struct ListDto {
            #[serde(default)]
            total: i64,
            #[serde(default)]
            list: Option<Vec<ItemDto>>,
        }

        let body = compact_json(&serde_json::json!({
            "page": page,
            "page_size": page_size,
        }))?;

        let env: ApiEnvelope<ListDto> = self.send(
            Method::POST,
            "/favorite/list",
            &BTreeMap::new(),
            Some(&body),
        )?;

        let data = env.data.ok_or_else(|| MediaError::Api {
            code: env.code,
            msg: env.msg.unwrap_or_else(|| "no data".into()),
        })?;

        Ok(Paged {
            total: data.total,
            items: data
                .list
                .unwrap_or_default()
                .into_iter()
                .map(|d| self.map_item(d))
                .collect(),
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    /// 标记已观看 / 未观看。走 `/item/watched`，不碰播放进度。
    pub fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        let method = if watched { Method::POST } else { Method::DELETE };
        self.write_ok(method, "/item/watched", item_id)
    }

    /// 移除观看记录：`DELETE /play/record`，继续观看里就不再出现。
    pub fn remove_play_record(&self, item_id: &str) -> Result<()> {
        self.write_ok(Method::DELETE, "/play/record", item_id)
    }

    /// 只关心 `code == 0` 的写接口。
    fn write_ok(&self, method: Method, path: &str, item_id: &str) -> Result<()> {
        let body = compact_json(&serde_json::json!({ "item_guid": item_id }))?;
        let env: ApiEnvelope<serde_json::Value> =
            self.send(method, path, &BTreeMap::new(), Some(&body))?;

        if env.code != 0 {
            return Err(MediaError::Api {
                code: env.code,
                msg: env.msg.unwrap_or_default(),
            });
        }
        Ok(())
    }

    pub fn report_progress(&self, item_id: &str, position: i64, _duration: i64) -> Result<()> {
        let media_guid = self.media_guid_for(item_id)?;

        let body = compact_json(&serde_json::json!({
            "item_guid": item_id,
            "media_guid": media_guid,
            "ts": position.max(0),
        }))?;

        let env: ApiEnvelope<serde_json::Value> =
            self.send(Method::POST, "/play/record", &BTreeMap::new(), Some(&body))?;

        if env.code != 0 {
            return Err(MediaError::Api {
                code: env.code,
                msg: env.msg.unwrap_or_default(),
            });
        }

        // 刚写进去的 ts 就是新的续播点：`play_payload` 里那份还是播放前的，
        // 不清的话关窗后 10 秒内回详情，续播点会停在上一处（播放中每 10 秒
        // 上报一次，不清的话几乎必然读到旧值）。
        self.invalidate_play_cache(item_id);
        Ok(())
    }

    /// 播放结束 / 关窗：先写续播点，看到片尾附近再标已观看。
    ///
    /// 飞牛的进度接口只写 `ts`，「看完」要另调 `/item/watched`——Emby /
    /// Jellyfin 服务端收到 Stopped 会顺手标，飞牛不会，客户端补上这一步。
    /// 阈值见 [`Self::finished`]；时长未知时不猜，宁可漏标不误标。
    pub fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        self.report_progress(item_id, position, duration)?;
        if Self::finished(position, duration) {
            self.set_watched(item_id, true)?;
        }
        Ok(())
    }

    /// 「看完」的阈值：看到片长的 90% 及以上就算。播完时 position 就是片长，
    /// 差几秒手动关窗的也算；中途关窗（<90%）不碰已看标记。
    fn finished(position: i64, duration: i64) -> bool {
        duration > 0 && position * 10 >= duration * 9
    }

    /// 丢掉某一部片的 `/play/info` 短缓存。
    ///
    /// 只在缓存正好是这一部片时才清：别的片的缓存跟这次回写无关。
    /// `/stream` 的轨道缓存不受影响：进度变了，文件轨道没变。
    fn invalidate_play_cache(&self, item_id: &str) {
        let mut cache = self
            .play_cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if cache.item == item_id {
            *cache = PlayCache::default();
        }
    }

    fn cached_stream(&self, media_guid: &str) -> Option<serde_json::Value> {
        let mut cache = self
            .stream_cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let fresh = cache
            .get(media_guid)
            .filter(|(at, _)| at.elapsed() < STREAM_CACHE_TTL)
            .map(|(_, value)| value.clone());
        if fresh.is_none() {
            cache.remove(media_guid);
        }
        fresh
    }

    fn remember_stream(&self, media_guid: &str, stream: &serde_json::Value) {
        if media_guid.is_empty() || stream.is_null() {
            return;
        }
        let mut cache = self
            .stream_cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if cache.len() >= STREAM_CACHE_MAX && !cache.contains_key(media_guid) {
            cache.clear();
        }
        cache.insert(media_guid.to_string(), (Instant::now(), stream.clone()));
    }

    fn remember_season_series(&self, season: &str, series: &str) {
        if season.is_empty() || series.is_empty() || season == series {
            return;
        }
        let mut cache = self
            .season_series
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if cache.len() >= SEASON_SERIES_CACHE_MAX && !cache.contains_key(season) {
            cache.clear();
        }
        cache.insert(season.to_string(), series.to_string());
    }

    fn cached_series_for_season(&self, season: &str) -> Option<String> {
        self.season_series
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .get(season)
            .cloned()
    }

    /// 拿条目对应的 media_guid：先用 `play_source` 记下的缓存，
    /// 没有就现查 `play/info`（比如客户端重启后直接播历史记录）。
    fn media_guid_for(&self, item_id: &str) -> Result<String> {
        if let Some(cached) = self
            .media_cache
            .lock()
            .ok()
            .and_then(|m| m.get(item_id).cloned())
            .filter(|v| !v.is_empty())
        {
            return Ok(cached);
        }

        #[derive(Deserialize)]
        struct InfoDto {
            #[serde(default)]
            media_guid: String,
        }

        let body = compact_json(&serde_json::json!({ "item_guid": item_id }))?;
        let env: ApiEnvelope<InfoDto> =
            self.send(Method::POST, "/play/info", &BTreeMap::new(), Some(&body))?;

        match env.data {
            Some(d) if !d.media_guid.is_empty() => Ok(d.media_guid),
            _ => Err(MediaError::Api {
                code: env.code,
                msg: env.msg.unwrap_or_else(|| "没有可播放的媒体文件".into()),
            }),
        }
    }

    fn map_item(&self, d: ItemDto) -> MediaItem {
        let kind = MediaKind::from_raw(d.item_type.as_deref().unwrap_or(""));

        // 刮削好的条目服务器会直接给集号；没刮削的目录只能从文件名里认。
        // 这一步放在核心里，四端看到的结果才一致。
        let episode_number = d
            .episode_number
            .filter(|v| *v > 0)
            .or_else(|| parse_episode_number(&d.title));
        let episode_count = d.number_of_episodes.filter(|v| *v > 0).or_else(|| {
            // 「（76集）」只有剧集/目录级别的标题才有意义。
            matches!(kind, MediaKind::Folder | MediaKind::Series)
                .then(|| parse_episode_count(&d.title))
                .flatten()
        });

        let resolution = first_string(
            d.media_stream
                .as_ref()
                .and_then(|m| m.resolutions.as_ref()),
        );

        let duration = d.duration.unwrap_or(0);
        let ts = d.ts.unwrap_or(0);

        let progress = if duration > 0 && ts > 0 {
            (ts as f64 / duration as f64).clamp(0.0, 1.0)
        } else if d.watched.unwrap_or(0) > 0 {
            1.0
        } else {
            0.0
        };

        MediaItem {
            id: d.guid,
            tmdb_id: matches!(kind, MediaKind::Movie | MediaKind::Series)
                .then(|| d.trim_id.as_deref().and_then(tmdb_from_trim))
                .flatten(),
            imdb_id: matches!(kind, MediaKind::Movie | MediaKind::Series)
                .then(|| d.imdb_id.clone())
                .flatten()
                .filter(|s| !s.is_empty()),
            title: d.title,
            kind,
            source_id: self.id.clone(),
            poster_path: d
                .poster
                .filter(|s| !s.is_empty())
                .or_else(|| d.poster_list.and_then(|p| p.into_iter().next()))
                .filter(|s| !s.is_empty()),
            parent_id: d.parent_guid.filter(|s| !s.is_empty()),
            parent_title: d.parent_title.filter(|s| !s.is_empty()),
            year: d
                .release_date
                .as_deref()
                .and_then(|s| s.get(..4))
                .and_then(|s| s.parse().ok()),
            runtime_seconds: (duration > 0).then_some(duration as u64),
            progress,
            is_favorite: d.is_favorite.unwrap_or(0) > 0,
            is_watched: d.watched.map(|v| v > 0),
            overview: empty_to_none(d.overview.unwrap_or_default()),
            resolution,
            last_played: d.watched_ts.filter(|v| *v > 0),

            season_number: d.season_number.filter(|v| *v > 0),
            episode_number,
            episode_count,
            local_episode_count: d.local_number_of_episodes.filter(|v| *v > 0),
            season_count: d.number_of_seasons.filter(|v| *v > 0),
            rating: d.vote_average.as_ref().and_then(json_number),
            release_date: empty_to_none(d.release_date.unwrap_or_default()),
            status: empty_to_none(d.status.unwrap_or_default()),
            backdrop_path: empty_to_none(d.backdrops.unwrap_or_default()),
            group_key: None,
            single_child_id: d.single_child_guid.filter(|s| !s.is_empty()),
            sources: Vec::new(),
        }
    }

    /// 条目详情：列表接口没有的简介、背景图、季集数。
    ///
    /// 注意飞牛对 `Episode` 的 `/item/<guid>` 返回空对象，调用方要按
    /// 「字段可能为空」处理；剧集的完整信息用 `children(series)` 已经够。
    pub fn item_detail(&self, item_id: &str) -> Result<MediaDetail> {
        // 飞牛大量字段会直接给 null（不只省略），所以字符串一律 Option，
        // 否则 serde 会整条解析失败。
        #[derive(Deserialize, Default)]
        struct DetailDto {
            #[serde(default)]
            guid: Option<String>,
            #[serde(default)]
            title: Option<String>,
            #[serde(default)]
            original_title: Option<String>,
            #[serde(default, rename = "type")]
            item_type: Option<String>,
            #[serde(default)]
            overview: Option<String>,
            #[serde(default)]
            posters: Option<String>,
            #[serde(default)]
            poster: Option<String>,
            /// 目录（Directory）没有 `posters`，只有 `poster_list` 数组。
            #[serde(default)]
            poster_list: Option<Vec<String>>,
            #[serde(default)]
            backdrops: Option<String>,
            #[serde(default)]
            logos: Option<String>,
            #[serde(default)]
            vote_average: Option<serde_json::Value>,
            #[serde(default)]
            release_date: Option<String>,
            #[serde(default)]
            runtime: Option<i32>,
            #[serde(default)]
            duration: Option<i64>,
            #[serde(default)]
            season_number: Option<i32>,
            #[serde(default)]
            episode_number: Option<i32>,
            #[serde(default)]
            number_of_seasons: Option<i32>,
            #[serde(default)]
            number_of_episodes: Option<i32>,
            #[serde(default)]
            local_number_of_seasons: Option<i32>,
            #[serde(default)]
            local_number_of_episodes: Option<i32>,
            #[serde(default)]
            status: Option<String>,
            #[serde(default)]
            play_item_guid: Option<String>,
            #[serde(default)]
            single_child_guid: Option<String>,
            /// 上一级 guid：季 → 剧集，单集 → 季。详情页靠它上溯整部剧。
            #[serde(default)]
            parent_guid: Option<String>,
            #[serde(default)]
            media_stream: Option<MediaStreamDto>,
            // 飞牛这三个也可能直接给 null：用 i32 会让整条详情解析失败，
            // 表面看是「详情为空」，实际一个 null 字段就全丢了。
            #[serde(default)]
            is_favorite: Option<i32>,
            #[serde(default)]
            is_watched: Option<i32>,
            /// IMDb id（`tt3190722`），刮削过的 Movie / TV 才有。
            #[serde(default)]
            imdb_id: Option<String>,
            /// 飞牛的 TMDB id：`tm<数字>`（电影）或 `tt<数字>`（剧集），
            /// 前缀只表示 TMDB 的类型，数字才是 id（见 `tmdb_from_trim`）。
            #[serde(default)]
            trim_id: Option<String>,
            /// genres：可能是名字数组，也可能是 TMDB genre id 数字数组，
            /// 先拿原始 Value，交给 `detail_genres` 解析。
            #[serde(default)]
            genres: Option<serde_json::Value>,
        }

        let path = format!("/item/{}", item_id);
        let env: ApiEnvelope<serde_json::Value> =
            self.send(Method::GET, &path, &BTreeMap::new(), None)?;

        let value = env.data.unwrap_or(serde_json::Value::Null);

        let d: DetailDto = serde_json::from_value(value).unwrap_or_default();
        let title = d.title.clone().unwrap_or_default();
        let episode_count = d
            .number_of_episodes
            .filter(|v| *v > 0)
            .or_else(|| parse_episode_count(&title));

        let item_type = d.item_type.as_deref().unwrap_or("");
        let season_guid = d
            .guid
            .as_deref()
            .filter(|s| !s.is_empty())
            .unwrap_or(item_id);
        let parent_guid = empty_to_none(d.parent_guid.unwrap_or_default());
        // 季详情自带所属剧集 id：顺手记下季→剧，播放记录补全剧集 id 时不用再查。
        if item_type == "Season" {
            if let Some(series) = parent_guid.as_deref() {
                self.remember_season_series(season_guid, series);
            }
        }
        let series_id = if item_type == "Season" {
            parent_guid.clone()
        } else {
            None
        };
        let season_name = if item_type == "Season" {
            empty_to_none(title.clone())
        } else {
            None
        };
        Ok(MediaDetail {
            id: d
                .guid
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| item_id.to_string()),
            title,
            kind: MediaKind::from_raw(item_type),
            season_number: d.season_number.filter(|v| *v > 0),
            episode_number: d.episode_number.filter(|v| *v > 0),
            original_title: empty_to_none(d.original_title.unwrap_or_default()),
            overview: empty_to_none(d.overview.unwrap_or_default()),
            poster_path: empty_to_none(d.posters.unwrap_or_default())
                .or_else(|| empty_to_none(d.poster.unwrap_or_default()))
                .or_else(|| {
                    d.poster_list
                        .and_then(|list| list.into_iter().find(|s| !s.is_empty()))
                }),
            backdrop_path: empty_to_none(d.backdrops.unwrap_or_default()),
            logo_path: empty_to_none(d.logos.unwrap_or_default()),
            rating: d.vote_average.as_ref().and_then(json_number),
            release_date: empty_to_none(d.release_date.unwrap_or_default()),
            runtime_seconds: match (d.runtime, d.duration) {
                (Some(m), _) if m > 0 => Some(m as u64 * 60),
                (_, Some(sec)) if sec > 0 => Some(sec as u64),
                _ => None,
            },
            season_count: d.number_of_seasons.filter(|v| *v > 0),
            local_season_count: d.local_number_of_seasons.filter(|v| *v > 0),
            episode_count,
            local_episode_count: d.local_number_of_episodes.filter(|v| *v > 0),
            status: empty_to_none(d.status.unwrap_or_default()),
            resolution: first_string(
                d.media_stream.as_ref().and_then(|m| m.resolutions.as_ref()),
            ),
            audio_type: first_string(
                d.media_stream.as_ref().and_then(|m| m.audio_type.as_ref()),
            ),
            color_range: first_string(
                d.media_stream
                    .as_ref()
                    .and_then(|m| m.color_range_type.as_ref()),
            ),
            next_item_id: None,
            play_item_id: empty_to_none(d.play_item_guid.unwrap_or_default()),
            single_child_id: empty_to_none(d.single_child_guid.unwrap_or_default()),
            parent_id: parent_guid,
            is_favorite: d.is_favorite.map(|v| v > 0),
            is_watched: d.is_watched.map(|v| v > 0),
            tmdb_id: d.trim_id.as_deref().and_then(tmdb_from_trim),
            imdb_id: d.imdb_id.and_then(|s| empty_to_none(s.trim().to_string())),
            genres: self.detail_genres(d.genres.as_ref()),
            series_id,
            series_name: None,
            season_name,
        })
    }

    /// 取 `/play/info` + `/stream` 的原始 JSON（10 秒缓存 + 单飞）。
    ///
    /// 详情页的「媒体信息」和「播放源」读的是同一份数据，以前各发一遍；
    /// 现在第二条调用直接复用，并发进来时也只让一条真的发请求。
    fn play_payload(&self, item_id: &str) -> Result<(serde_json::Value, serde_json::Value)> {
        let mut cache = self
            .play_cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());

        if cache.item == item_id {
            if cache.ready {
                let fresh = cache
                    .at
                    .map(|at| at.elapsed() < PLAY_CACHE_TTL)
                    .unwrap_or(false);
                if fresh {
                    if let (Some(info), Some(stream)) = (cache.info.clone(), cache.stream.clone()) {
                        return Ok((info, stream));
                    }
                }
            } else {
                // 另一条线程正在取同一部片：等它，别重复打服务器。
                let (guard, _) = self
                    .play_idle
                    .wait_timeout(cache, Duration::from_secs(30))
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                cache = guard;
                if cache.item == item_id && cache.ready {
                    if let (Some(info), Some(stream)) = (cache.info.clone(), cache.stream.clone()) {
                        return Ok((info, stream));
                    }
                }
            }
        }

        // 自己取：先把标记立起来，其它线程进来会等在上面。
        cache.item = item_id.to_string();
        cache.ready = false;
        cache.info = None;
        cache.stream = None;
        drop(cache);

        let result = self.fetch_play_payload(item_id);

        let mut cache = self
            .play_cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        match &result {
            Ok((info, stream)) => {
                cache.item = item_id.to_string();
                cache.ready = true;
                cache.info = Some(info.clone());
                cache.stream = Some(stream.clone());
                cache.at = Some(Instant::now());
            }
            Err(_) => {
                cache.item.clear();
                cache.ready = false;
            }
        }
        drop(cache);
        self.play_idle.notify_all();
        result
    }

    /// 真正的两次请求：`/play/info` 拿 media_guid，`/stream` 拿轨道和文件信息。
    fn fetch_play_payload(
        &self,
        item_id: &str,
    ) -> Result<(serde_json::Value, serde_json::Value)> {
        let body = compact_json(&serde_json::json!({ "item_guid": item_id }))?;
        let env: ApiEnvelope<serde_json::Value> =
            self.send(Method::POST, "/play/info", &BTreeMap::new(), Some(&body))?;
        let info = env.data.ok_or_else(|| MediaError::Api {
            code: env.code,
            msg: env.msg.unwrap_or_else(|| "no play info".into()),
        })?;

        let media_guid = pick_str(&info, &["media_guid"]).unwrap_or_default();
        if media_guid.is_empty() {
            return Err(MediaError::Other("该条目没有可播放的媒体文件".into()));
        }
        if let Ok(mut cache) = self.media_cache.lock() {
            cache.insert(item_id.to_string(), media_guid.clone());
        }

        // 只有带文件才需要 /stream；失败时退回 play/info 里的信息。
        // 同一 media_guid 的 /stream 结果长期缓存：重播 / 切回时只剩一次
        // /play/info（续播点）请求，不必再等一轮 /stream。
        let stream = match self.cached_stream(&media_guid) {
            Some(stream) => stream,
            None => {
                let stream_body = compact_json(&serde_json::json!({
                    "media_guid": media_guid,
                    "ip": "00000000-0000-4000-8000-000000000000",
                    "header": { "User-Agent": ["DVPlayer"] }
                }))?;
                let fetched = self
                    .send::<serde_json::Value>(
                        Method::POST,
                        "/stream",
                        &BTreeMap::new(),
                        Some(&stream_body),
                    )
                    .ok()
                    .and_then(|e| e.data)
                    .unwrap_or(serde_json::Value::Null);
                if !fetched.is_null() {
                    self.remember_stream(&media_guid, &fetched);
                }
                fetched
            }
        };

        Ok((info, stream))
    }

    /// 取播放所需的一切：直链、续播点、音轨/字幕轨、HDR 信息。
    ///
    /// 飞牛的原生播放链路是两步：
    ///   1. `POST /play/info`（item_guid）→ 拿到 media_guid 与各轨 guid；
    ///   2. `POST /stream`（media_guid）→ 视频/音频/字幕轨详情；
    ///   3. 直链是 `GET /media/range/{media_guid}`，需要 `Authorization`，支持 Range。
    pub fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        #[derive(Deserialize, Default)]
        struct InfoDto {
            #[serde(default)]
            media_guid: String,
            #[serde(default)]
            video_guid: String,
            #[serde(default)]
            audio_guid: String,
            #[serde(default)]
            subtitle_guid: String,
            // 服务端会把这些数值给成 null（list 里的 ts 已是 Option），
            // 非 Option 会让整条 play_info 解析失败、play_source 直接报错。
            #[serde(default)]
            ts: Option<i64>,
            #[serde(default)]
            item: Option<DetailDto>,
            #[serde(default)]
            direct_link_audio_index: i32,
        }

        #[derive(Deserialize)]
        struct DetailDto {
            #[serde(default)]
            title: String,
            #[serde(default)]
            overview: String,
            #[serde(default)]
            posters: String,
            #[serde(default)]
            backdrops: String,
            #[serde(default)]
            duration: Option<i64>,
            #[serde(default)]
            media_stream: Option<StreamMetaDto>,
        }

        #[derive(Deserialize, Default)]
        struct StreamMetaDto {
            #[serde(default)]
            resolutions: Vec<String>,
            #[serde(default)]
            color_range_type: Vec<String>,
            #[serde(default)]
            audio_type: Vec<String>,
        }

        #[derive(Deserialize, Default)]
        struct StreamDto {
            #[serde(default)]
            video_stream: Option<VideoDto>,
            #[serde(default)]
            audio_streams: Vec<AudioDto>,
            #[serde(default)]
            subtitle_streams: Vec<SubtitleDto>,
        }

        #[derive(Deserialize, Default)]
        struct VideoDto {
            #[serde(default)]
            codec_name: String,
            #[serde(default)]
            resolution_type: String,
            #[serde(default)]
            color_range_type: String,
            #[serde(default)]
            dv_profile: i32,
            /// 片长（秒）。有些条目 `play/info` 的 `item.duration` 是 0
            /// （刮削没写 / 短剧），只有 `/stream` 里这份是对的。
            #[serde(default)]
            duration: Option<i64>,
        }

        #[derive(Deserialize, Default)]
        struct AudioDto {
            #[serde(default)]
            guid: String,
            #[serde(default)]
            language: String,
            #[serde(default)]
            codec_name: String,
            #[serde(default)]
            profile: String,
            #[serde(default)]
            channels: i32,
            #[serde(default)]
            is_default: i32,
        }

        #[derive(Deserialize, Default)]
        struct SubtitleDto {
            #[serde(default)]
            guid: String,
            #[serde(default)]
            language: String,
            #[serde(default)]
            codec_name: String,
            #[serde(default)]
            format: String,
            #[serde(default)]
            is_external: i32,
            #[serde(default)]
            is_bitmap: i32,
        }

        // 详情页同时要「媒体信息」和「播放源」：两者是同一对 /play/info + /stream，
        // 走 play_payload 的短缓存，第二条请求不再打服务器。
        let (info_value, stream_value) = self.play_payload(item_id)?;
        // 条目级 DV 标志要在 /stream 解析之前从原始 JSON 里取：media_stream 的字段
        // 形状不稳定（数组 / 字符串 / null），统一走 Value 版判定，别依赖下面
        // StreamMetaDto 的强类型解析（形状一变整条解析失败，兜底就静默丢了）。
        let meta_dolby_vision = item_level_dolby_vision(&info_value);
        let info: InfoDto = serde_json::from_value(info_value).unwrap_or_default();
        let stream: StreamDto = serde_json::from_value(stream_value).unwrap_or_default();

        let detail = info.item.unwrap_or_else(|| DetailDto {
            title: String::new(),
            overview: String::new(),
            posters: String::new(),
            backdrops: String::new(),
            duration: None,
            media_stream: None,
        });

        let meta = detail.media_stream.unwrap_or_default();
        let video = stream.video_stream.unwrap_or_default();

        let color_range = if !video.color_range_type.is_empty() {
            Some(video.color_range_type.clone())
        } else {
            meta.color_range_type.first().cloned()
        };

        let resolution = if !video.resolution_type.is_empty() {
            Some(video.resolution_type.clone())
        } else {
            meta.resolutions.first().cloned()
        };

        let audio_streams: Vec<AudioTrack> = stream
            .audio_streams
            .into_iter()
            .map(|a| AudioTrack {
                guid: a.guid,
                // 飞牛直接给原始语言码（`zz-unknown` 这种），和其它源一样归一化。
                language: language_label(&a.language),
                codec: empty_to_none(a.codec_name),
                profile: empty_to_none(a.profile),
                channels: a.channels,
                is_default: a.is_default > 0,
            })
            .collect();

        // 飞牛在 play/info 里给的是「上次用的音轨下标」，优先用它。
        let audio_streams = if info.direct_link_audio_index >= 0 {
            audio_streams
                .into_iter()
                .enumerate()
                .map(|(i, mut a)| {
                    a.is_default = i as i32 == info.direct_link_audio_index;
                    a
                })
                .collect()
        } else {
            audio_streams
        };

        let subtitle_streams: Vec<SubtitleTrack> = stream
            .subtitle_streams
            .into_iter()
            .map(|s| SubtitleTrack {
                guid: s.guid,
                language: language_label(&s.language),
                codec: empty_to_none(s.codec_name),
                format: empty_to_none(s.format),
                is_external: s.is_external > 0,
                is_bitmap: s.is_bitmap > 0,
                // 飞牛还没有确认的视频外挂字幕下载端点，先不给地址。
                url: None,
            })
            .collect();

        let poster = if detail.posters.is_empty() {
            empty_to_none(detail.backdrops)
        } else {
            Some(detail.posters)
        };

        if let Ok(mut cache) = self.media_cache.lock() {
            cache.insert(item_id.to_string(), info.media_guid.clone());
        }

        Ok(PlaySource {
            item_id: item_id.to_string(),
            title: detail.title,
            url: format!("{}/v/api/v1/media/range/{}", self.base, info.media_guid),
            headers: self.auth_headers(),
            is_direct: true,
            disc: false,
            media_guid: info.media_guid,
            video_guid: empty_to_none(info.video_guid),
            audio_guid: empty_to_none(info.audio_guid),
            subtitle_guid: empty_to_none(info.subtitle_guid),
            position_seconds: info.ts.unwrap_or(0).max(0) as u64,
            // 优先 `play/info` 的片长；它是 0 时退到 `/stream` 的
            // `video_stream.duration`——短剧 / 没刮削的条目只在那里给真值，
            // 否则「资源」卡的进度恒为 0，永远显示「未看」。
            duration_seconds: pick_duration(detail.duration, video.duration),
            overview: empty_to_none(detail.overview),
            poster_path: poster,
            resolution,
            color_range,
            // /stream 的 dv_profile 可能是 0（字段缺失，或多版本选择给了别的版本）：
            // 服务端探测库在条目级 media_stream 里有 DV 标记时以它兜底，把 DV 标志
            // 带进 PlaySource——播放端起播前就能定软解 / 发起远端探测，不再赌起播后
            // 的补判窗。profile 号仍以 /stream 为准（条目级标记给不出 P5 / P7 / P8），
            // 所以这里只置标志、dv_profile 保持 None，由播放端补判 / 探测定案。
            dolby_vision: video.dv_profile > 0 || meta_dolby_vision,
            // 飞牛的 /stream 给得出 profile：起播前就能定 P5 软解 / P7·P8 的 SDR 呈现。
            dv_profile: (video.dv_profile > 0).then_some(video.dv_profile),
            video_codec: if video.codec_name.is_empty() {
                None
            } else {
                Some(video.codec_name)
            },
            audio_codec: meta.audio_type.first().cloned(),
            audio_streams,
            subtitle_streams,
            proxy: self.proxy.clone(),
            audio_url: String::new(),
            decryption_key: String::new(),
        })
    }

    /// 详情页「媒体信息」：`/play/info` 拿 media_guid，再 `/stream` 取轨道明细。
    ///
    /// 飞牛给的字段没有 Emby 全，取不到的项留空，界面自动跳过。
    pub fn media_info(&self, item_id: &str) -> Result<MediaInfo> {
        // 和播放源共用一次 /play/info + /stream（10 秒缓存）：详情页两条调用
        // 只打一轮服务器，也不再单独问 /stream/list（实测该端点返回 null）。
        let (info_value, data) = self.play_payload(item_id)?;
        if data.is_null() {
            return Err(MediaError::Other("服务器没有返回媒体信息".into()));
        }
        // 条目级 DV 标记（play/info 的 media_stream）：/stream 缺 DV 字段时面板的
        // 「Dolby Vision」靠它，和 play_source 的交叉兜底同一口径。
        let meta_dolby_vision = item_level_dolby_vision(&info_value);

        let video = data.get("video_stream").map(|v| {
            let resolution = pick_str(v, &["resolution_type"]);
            // color_range_type 缺失时不静默默填 "SDR"：/stream 的字段状态不稳定
            // （探测库 / 多版本选择），默填会让面板的「SDR」看起来是确定结论，
            // 把条目级 DV 标记和「未提供」警告行都堵死（DV 片显示成 SDR 的指纹
            // 就是这么来的）。留 None：面板按「播放源标记 → DV 标志 → 未提供 +
            // 警告行」的顺序回退，动态范围如实说不知道。
            let color = pick_str(v, &["color_range_type", "color_range"]);

            // 卡片标题：`1080p SDR`，和服务器自己的「文件媒体信息」一致。
            let title = [resolution.clone(), color.clone()]
                .into_iter()
                .flatten()
                .collect::<Vec<_>>()
                .join(" ");

            VideoInfo {
                title: (!title.is_empty()).then_some(title),
                codec: pick_str(v, &["codec_name", "codec"]).map(|c| c.to_uppercase()),
                width: pick_i32(v, &["width"]),
                height: pick_i32(v, &["height"]),
                frame_rate: pick_f64(v, &["avg_frame_rate", "frame_rate", "r_frame_rate"]),
                bit_rate: pick_i64(v, &["bps", "bit_rate", "bitrate"]),
                color_range: color,
                profile: pick_str(v, &["profile"]),
                level: pick_f64(v, &["level"]),
                aspect_ratio: pick_str(v, &["display_aspect_ratio", "aspect_ratio"]),
                // 飞牛给的是 `progressive=1`，取反才是交错。
                interlaced: pick_bool(v, &["progressive"]).map(|p| !p).or_else(|| {
                    pick_bool(v, &["is_interlaced", "interlaced", "field_order"])
                }),
                bit_depth: pick_i32(v, &["bit_depth", "bits_per_raw_sample"]),
                pixel_format: pick_str(v, &["pix_fmt", "pixel_format"]),
                // /stream 的 dv_profile 缺省 / 为 0 时用条目级标记兜底（同
                // play_source 口径）：面板的 DV 呈现不能只赌 /stream 一个字段。
                dolby_vision: pick_i32(v, &["dv_profile"]).unwrap_or(0) > 0 || meta_dolby_vision,
            }
        });

        let audios = data
            .get("audio_streams")
            .and_then(|v| v.as_array())
            .map(|list| {
                list.iter()
                    .map(|a| AudioInfo {
                        title: pick_str(a, &["title"]),
                        // 飞牛没识别出语言时写 `und`，界面显示「--」更清楚。
                        language: pick_str(a, &["language"])
                            .and_then(|l| language_label(&l)),
                        codec: pick_str(a, &["codec_name", "codec"]).map(|c| c.to_uppercase()),
                        profile: pick_str(a, &["profile"]),
                        layout: pick_str(a, &["channel_layout"]),
                        bit_rate: pick_i64(a, &["bps", "bit_rate", "bitrate"]),
                        channels: pick_i32(a, &["channels"]),
                        sample_rate: pick_i32(a, &["sample_rate"]),
                        is_default: pick_i32(a, &["is_default"]).unwrap_or(0) > 0,
                        is_external: pick_i32(a, &["is_external"]).unwrap_or(0) > 0,
                    })
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();

        let subtitles = data
            .get("subtitle_streams")
            .and_then(|v| v.as_array())
            .map(|list| {
                list.iter()
                    .map(|t| SubtitleInfo {
                        title: pick_str(t, &["title"]),
                        language: pick_str(t, &["language"])
                            .and_then(|l| language_label(&l)),
                        codec: pick_str(t, &["codec_name", "codec"]).map(|c| c.to_uppercase()),
                        format: pick_str(t, &["format"]),
                        is_default: pick_i32(t, &["is_default"]).unwrap_or(0) > 0,
                        is_bitmap: pick_i32(t, &["is_bitmap"]).unwrap_or(0) > 0,
                        is_external: pick_i32(t, &["is_external"]).unwrap_or(0) > 0,
                    })
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();

        // `/stream` 的 `file_stream`：path / size / create_time（毫秒）。
        // 详情页的「文件信息」三项都来自这里；create_time 是入库时间，不是文件 mtime。
        let file = data.get("file_stream");
        let path = file
            .and_then(|f| pick_str(f, &["path"]))
            .filter(|p| !p.is_empty());
        let size_bytes = file
            .and_then(|f| pick_i64(f, &["size"]))
            .filter(|v| *v > 0)
            .map(|v| v as u64);
        let added_at = file
            .and_then(|f| pick_i64(f, &["create_time"]))
            .filter(|v| *v > 0)
            .map(|ms| ms / 1000)
            .filter(|s| *s > 0);

        Ok(MediaInfo {
            path,
            size_bytes,
            added_at,
            video,
            audios,
            subtitles,
        })
    }

    /// 演职人员：`POST /person/list/<guid>`。
    ///
    /// 这个端点各版本行为不一致（有的要空 body、有的要 GET），按顺序试一遍，
    /// 第一个给出非空列表的为准；全空就是服务器没刮到人。
    pub fn people(&self, item_id: &str) -> Result<Vec<Person>> {
        let path = format!("/person/list/{}", item_id);
        let empty_body = compact_json(&serde_json::json!({}))?;
        let guid_body = compact_json(&serde_json::json!({ "item_guid": item_id }))?;

        // 端点有效时可能只回 `{"list":[],"total":0}`——那也算拿到答案，别再换姿势问。
        let attempts = [
            (Method::POST, path.as_str(), None),
            (Method::POST, path.as_str(), Some(empty_body.as_str())),
            (Method::POST, "/person/list", Some(guid_body.as_str())),
        ];

        let mut data = serde_json::Value::Null;

        for (method, target, body) in attempts {
            let Ok(env) = self.send::<serde_json::Value>(
                method.clone(),
                target,
                &BTreeMap::new(),
                body,
            ) else {
                continue;
            };

            if let Some(value) = env.data.filter(|v| !v.is_null()) {
                data = value;
                break;
            }
        }

        let Some(list) = list_of(&data) else {
            return Ok(Vec::new());
        };

        Ok(list
            .iter()
            .filter_map(|p| {
                let name = pick_str(p, &["name", "person_name", "title"])?;
                let image = pick_str(
                    p,
                    &["profile_path", "poster", "avatar", "image", "thumb", "poster_path"],
                )
                    // 外部完整地址走不了 sys/img，丢掉。
                    .filter(|path| !path.starts_with("http"));

                Some(Person {
                    id: pick_str(p, &["guid", "person_guid", "id"]).unwrap_or_default(),
                    name,
                    role: pick_str(p, &["character", "role", "actor_role"]),
                    job: pick_str(p, &["job", "type", "position", "department"])
                        .and_then(|job| job_label(&job)),
                    image_path: image,
                })
            })
            .collect())
    }

    /// 演员作品：`GET /item/list?person_guid=<guid>`（和库列表同一个端点，
    /// 只是多带一个 person_guid 过滤）。
    /// 某个人的作品：`POST /person/item/list`。
    ///
    /// 飞牛网页的人物页（`/v/person/<guid>`）就是调这个：body 带 `person_guid`、
    /// 分页和 `job` 过滤。之前用的 `POST /item/list` + person_guid 会把过滤条件
    /// 忽略掉——随便点谁都返回整库的前 500 条。
    pub fn person_works(&self, person_id: &str) -> Result<Vec<MediaItem>> {
        #[derive(Deserialize, Default)]
        struct ListDto {
            #[serde(default)]
            list: Option<Vec<ItemDto>>,
        }

        // 演职人员卡上可能是演员 / 导演 / 编剧，按顺序试，最后不带过滤兜一次。
        for job in [Some("Actor"), Some("Director"), Some("Writer"), None] {
            let mut body = serde_json::json!({
                "person_guid": person_id,
                "page": 1,
                "page_size": 200,
                "sort_column": "update_time",
                "sort_type": "desc",
            });

            if let Some(job) = job {
                body["job"] = serde_json::Value::from(job);
            }

            let body = compact_json(&body)?;
            let env: ApiEnvelope<serde_json::Value> =
                self.send(Method::POST, "/person/item/list", &BTreeMap::new(), Some(&body))?;

            let raw = env.data.unwrap_or(serde_json::Value::Null);

            let data: ListDto = serde_json::from_value(raw).unwrap_or_default();
            let items: Vec<MediaItem> = data
                .list
                .unwrap_or_default()
                .into_iter()
                .map(|d| self.map_item(d))
                .collect();

            if !items.is_empty() {
                return Ok(items);
            }
        }

        Ok(Vec::new())
    }

    /// 海报地址：图片接口只认 Authorization 头，调用方要带着头去取字节。
    pub fn image_source(&self, path: &str) -> Result<ImageSource> {
        if path.is_empty() {
            return Err(MediaError::Other("empty image path".into()));
        }

        let normalized = if path.starts_with('/') {
            path.to_string()
        } else {
            format!("/{}", path)
        };

        Ok(ImageSource {
            url: format!("{}/v/api/v1/sys/img{}", self.base, normalized),
            headers: self.auth_headers(),
            proxy: self.proxy.clone(),
            object_id: None,
        })
    }

    /// 飞牛图片接口支持 `?w=<像素>` 在服务端缩放（实测 300px 海报 9KB，
    /// 原图 1.2MB）。界面按显示宽度的 2 倍传，别再把原图整张拉下来。
    pub fn image_source_sized(&self, path: &str, width: u32) -> Result<ImageSource> {
        let mut source = self.image_source(path)?;
        if width > 0 {
            source.url = format!("{}?w={}", source.url, width);
        }
        Ok(source)
    }

    fn auth_headers(&self) -> Vec<HttpHeader> {
        self.auth
            .token()
            .map(|t| {
                vec![HttpHeader {
                    name: "Authorization".into(),
                    value: t,
                }]
            })
            .unwrap_or_default()
    }

    fn send<T: for<'de> Deserialize<'de>>(
        &self,
        method: Method,
        path: &str,
        query: &BTreeMap<String, String>,
        body_json: Option<&str>,
    ) -> Result<ApiEnvelope<T>> {
        self.send_with_timeout(method, path, query, body_json, None)
    }

    fn send_with_timeout<T: for<'de> Deserialize<'de>>(
        &self,
        method: Method,
        path: &str,
        query: &BTreeMap<String, String>,
        body_json: Option<&str>,
        timeout: Option<Duration>,
    ) -> Result<ApiEnvelope<T>> {
        // 记下发请求时用的凭据版本号：鉴权类错误后拿它判断凭据是否已被别人刷新。
        let version = self.auth.version();
        let result =
            self.send_once(method.clone(), path, query, body_json, timeout);

        // 鉴权类错误：重登一次，用新 token 重发原请求。飞牛的鉴权失败不走
        // HTTP 401，而是 HTTP 200 + 信封 `code == -2`（Auth Failed，见
        // docs/FNOS-API.md §8）；HTTP 401 也一并认（个别接口 / 反代可能直接回）。
        // 收敛与防递归见 [`crate::sources::auth`]；重试自身不再自愈。
        match &result {
            Err(err) if is_fnos_auth_error(err) && !auth::login_busy() => {
                self.auth.recover(version, || self.relogin())?;
                return self.send_once(method, path, query, body_json, timeout);
            }
            _ => {}
        }
        result
    }

    fn send_once<T: for<'de> Deserialize<'de>>(
        &self,
        method: Method,
        path: &str,
        query: &BTreeMap<String, String>,
        body_json: Option<&str>,
        timeout: Option<Duration>,
    ) -> Result<ApiEnvelope<T>> {
        let full_path = format!("{}{}", API_PREFIX, path);
        let qs = build_query(query);
        let url = if qs.is_empty() {
            format!("{}{}", self.base, full_path)
        } else {
            format!("{}{}?{}", self.base, full_path, qs)
        };

        let mut request = self.http.request(method.clone(), &url);
        if let Some(timeout) = timeout {
            request = request.timeout(timeout);
        }

        if let Some(token) = self.auth.token() {
            request = request.header("Authorization", token);
            request = request.header(
                "authx",
                sign(&full_path, query, body_json, method.as_str()),
            );
        }

        if let Some(body) = body_json {
            request = request
                .header("Content-Type", "application/json")
                .body(body.to_string());
        }

        let response = request.send().map_err(super::http_error)?;
        super::ensure_same_host(&response, &self.base)?;
        let status = response.status();
        let text = response.text()?;

        let envelope: ApiEnvelope<T> =
            serde_json::from_str(&text).map_err(|e| MediaError::Api {
                code: status.as_u16() as i64,
                msg: format!(
                    "parse error at {}:{} ({}) | {}",
                    e.line(),
                    e.column(),
                    e,
                    truncate(&text, 160)
                ),
            })?;

        // 飞牛把业务错误放在 HTTP 200 的 `code` 里（token 过期、无权限等）：
        // 以前直接读 data，data 为空时界面显示「没有内容」，看不出是登录失效。
        if envelope.code != 0 {
            return Err(MediaError::Api {
                code: envelope.code,
                msg: envelope
                    .msg
                    .unwrap_or_else(|| "飞牛接口返回错误".into()),
            });
        }

        Ok(envelope)
    }
}

/// 飞牛的鉴权类错误：信封 `code == -2`（Auth Failed，token 过期 / 无效，
/// 见 docs/FNOS-API.md §8）或 HTTP 401。原样重试没有意义，重登才有。
fn is_fnos_auth_error(err: &MediaError) -> bool {
    auth::is_auth_error(err) || matches!(err, MediaError::Api { code: -2, .. })
}

/// 按**字符**截断：`&s[..n]` 切在 UTF-8 字符中间会 panic（中文响应很常见）。
fn truncate(value: &str, max: usize) -> String {
    match value.char_indices().nth(max) {
        Some((idx, _)) => format!("{}…", &value[..idx]),
        None => value.to_string(),
    }
}

/// 飞牛的评分字段有时是 `"0"`、有时是 `8.046...`，统一成 f64。
fn json_number(value: &serde_json::Value) -> Option<f64> {
    value
        .as_f64()
        .or_else(|| value.as_str().and_then(|s| s.parse().ok()))
        .filter(|v| *v > 0.0)
}

fn empty_to_none(value: String) -> Option<String> {
    if value.is_empty() {
        None
    } else {
        Some(value)
    }
}

/// 片长取哪个：`play/info` 的 `item.duration` 优先，它是 0 / 缺失时退到
/// `/stream` 的 `video_stream.duration`。
///
/// 短剧、刮削没写片长的条目只在前者给 0、后者给真值；不回退的话
/// 「资源」卡的进度恒为 0，永远显示「未看」，而播放键上却是「第 11 集 00:06」。
fn pick_duration(play_info: Option<i64>, video_stream: Option<i64>) -> u64 {
    play_info
        .filter(|v| *v > 0)
        .or(video_stream.filter(|v| *v > 0))
        .unwrap_or(0)
        .max(0) as u64
}

/// 飞牛把 TMDB id 放在 `trim_id`：电影是 `tm<id>`、剧集是 `tt<id>`。
///
/// 前缀说的是 TMDB 的**类型**（movie / tv），不是别的站；数字部分才是 id。
/// 实测：`tm1204680` → `themoviedb.org/movie/1204680`，`tt61609` →
/// `themoviedb.org/tv/61609`。只认纯数字，`Directory`（未刮削）返回空串时给 None。
pub(crate) fn tmdb_from_trim(raw: &str) -> Option<String> {
    let digits = raw
        .trim()
        .strip_prefix("tm")
        .or_else(|| raw.trim().strip_prefix("tt"))?;
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some(digits.to_string())
}

/// 从标题里认集号：`S01E76`、`第 76 集`、`EP06`。
///
/// 刮削好的剧集由服务器给 `episode_number`，这里只是给没刮削的目录兜底；
/// 放在核心里，四端（桌面 / Android / TV）看到的集号才一致。
pub(crate) fn parse_episode_number(title: &str) -> Option<i32> {
    parse_sxxexx(title)
        .or_else(|| parse_between(title, '第', '集'))
        .or_else(|| parse_ep_prefix(title))
}

/// 从标题里认总集数，只认括号里的：`异能寻生机（76集）`。
///
/// 「第 76 集」是单集标题，不能当总集数，所以必须有括号。
pub(crate) fn parse_episode_count(title: &str) -> Option<i32> {
    let chars: Vec<char> = title.chars().collect();

    for (i, &c) in chars.iter().enumerate() {
        if c != '集' {
            continue;
        }

        // 往前跳过空格，再取连续数字。
        let mut start = i;
        while start > 0 && chars[start - 1].is_whitespace() {
            start -= 1;
        }

        let end = start;
        while start > 0 && chars[start - 1].is_ascii_digit() {
            start -= 1;
        }

        if start == end || start == 0 {
            continue;
        }

        // 数字前面必须是左括号。
        if !matches!(chars[start - 1], '（' | '(') {
            continue;
        }

        let digits: String = chars[start..end].iter().collect();
        if let Ok(count) = digits.parse::<i32>() {
            if count > 0 && count <= 2000 {
                return Some(count);
            }
        }
    }

    None
}

/// `S01E76` / `s1e7`
fn parse_sxxexx(title: &str) -> Option<i32> {
    let bytes = title.as_bytes();

    for (i, &byte) in bytes.iter().enumerate() {
        if byte != b'S' && byte != b's' {
            continue;
        }

        let mut j = i + 1;
        let mut season_len = 0;
        while j < bytes.len() && bytes[j].is_ascii_digit() && season_len < 2 {
            j += 1;
            season_len += 1;
        }

        if season_len == 0 || j >= bytes.len() || (bytes[j] != b'E' && bytes[j] != b'e') {
            continue;
        }

        j += 1;
        let mut episode = String::new();
        while j < bytes.len() && bytes[j].is_ascii_digit() && episode.len() < 4 {
            episode.push(bytes[j] as char);
            j += 1;
        }

        if let Ok(number) = episode.parse::<i32>() {
            if number > 0 {
                return Some(number);
            }
        }
    }

    None
}

/// `第 76 集`
fn parse_between(title: &str, start: char, end: char) -> Option<i32> {
    let offset = title.find(start)?;
    let rest = &title[offset + start.len_utf8()..];
    let tail = rest.find(end)?;
    let digits: String = rest[..tail].chars().filter(|c| !c.is_whitespace()).collect();

    digits.parse::<i32>().ok().filter(|n| *n > 0)
}

/// `EP06`
fn parse_ep_prefix(title: &str) -> Option<i32> {
    let lower = title.to_ascii_lowercase();
    let offset = lower.rfind("ep")?;
    let rest = &title[offset + 2..];
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();

    digits.parse::<i32>().ok().filter(|n| *n > 0)
}

#[derive(Debug, Deserialize)]
struct ItemDto {
    #[serde(default)]
    guid: String,
    #[serde(default)]
    title: String,
    #[serde(default, rename = "type")]
    item_type: Option<String>,
    #[serde(default)]
    poster: Option<String>,
    #[serde(default)]
    poster_list: Option<Vec<String>>,
    #[serde(default)]
    parent_guid: Option<String>,
    #[serde(default)]
    parent_title: Option<String>,
    /// 所属剧名，单集才有值。
    #[serde(default)]
    tv_title: Option<String>,
    #[serde(default)]
    is_favorite: Option<i32>,
    #[serde(default)]
    watched: Option<i32>,
    #[serde(default)]
    watched_ts: Option<i64>,
    /// 总时长（秒）。
    #[serde(default)]
    duration: Option<i64>,
    /// 上次看到的位置（秒）。飞牛的续播进度放在这里。
    #[serde(default)]
    ts: Option<i64>,
    #[serde(default)]
    media_stream: Option<MediaStreamDto>,

    // —— 刮削信息（TV / Movie 才有，Directory 多为空）——
    #[serde(default)]
    overview: Option<String>,
    #[serde(default)]
    backdrops: Option<String>,
    /// 评分：飞牛有时给字符串 "0"，有时给数字，用 Value 兜住。
    #[serde(default)]
    vote_average: Option<serde_json::Value>,
    #[serde(default)]
    release_date: Option<String>,
    // 服务器可能给 null，所以一律用 Option。
    #[serde(default)]
    number_of_seasons: Option<i32>,
    #[serde(default)]
    number_of_episodes: Option<i32>,
    #[serde(default)]
    local_number_of_episodes: Option<i32>,
    #[serde(default)]
    single_child_guid: Option<String>,
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    season_number: Option<i32>,
    #[serde(default)]
    episode_number: Option<i32>,
    /// IMDb id（`tt3190722`），刮削过的 Movie / TV 才有。
    #[serde(default)]
    imdb_id: Option<String>,
    /// 飞牛的 TMDB id：`tm<数字>`（电影）或 `tt<数字>`（剧集）。
    #[serde(default)]
    trim_id: Option<String>,
}

/// 列表和详情里的 `media_stream`。
///
/// 飞牛这几个字段的形状不稳定：`resolutions` 是数组，`audio_type` 在列表里
/// 可能是 `null`、也可能直接是字符串，详情里又是数组。用 `Value` 兜住，
/// 取值统一走 [`first_string`]。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub(crate) struct MediaStreamDto {
    #[serde(default)]
    pub resolutions: Option<serde_json::Value>,
    #[serde(default)]
    pub audio_type: Option<serde_json::Value>,
    #[serde(default)]
    pub color_range_type: Option<serde_json::Value>,
}

/// `/episode/list/<guid>` 的返回是否「全是这一季的集」。
///
/// 只认「每条都是 Episode 且 parent_guid 指向请求的季」：给剧集 guid 时
/// 某些版本可能回整部剧的集（parent_guid 是各季），不校验的话季列表会被
/// 错换成集列表。缺字段的返回一律判不一致，回退通用路径（宁可慢不错）。
fn season_list_consistent(list: &[ItemDto], season_guid: &str) -> bool {
    !list.is_empty()
        && list.iter().all(|d| {
            d.item_type.as_deref() == Some("Episode")
                && d.parent_guid.as_deref() == Some(season_guid)
        })
}

/// 演员列表：直接是数组，或包在 `list` / `persons` 里。
fn list_of(data: &serde_json::Value) -> Option<Vec<serde_json::Value>> {
    data.as_array()
        .cloned()
        .or_else(|| data.get("list").and_then(|v| v.as_array()).cloned())
        .or_else(|| data.get("persons").and_then(|v| v.as_array()).cloned())
        .or_else(|| data.get("data").and_then(|v| v.as_array()).cloned())
}

/// `/play/info` 条目级 `media_stream.color_range_type` 里有没有 Dolby Vision 标记。
///
/// 飞牛这几个字段的形状不稳定（数组 / 字符串 / null 都见过，见 [`MediaStreamDto`]），
/// 所以直接吃原始 JSON：数组是多版本条目的标记集合（如 `["DolbyVision", "HDR10"]`），
/// 任一项带 DV 标记就算。`/stream` 的 `dv_profile` 缺失或为 0 时，播放源与面板的
/// DV 标志靠它兜底（R2 实证：同一片条目级给 DV+HDR10、/stream 给 0/HDR10）。
/// 它只是「候选」信号：具体 profile 仍由 /stream、起播补判或远端探测定案，
/// 不凭它单独决定软解。
fn item_level_dolby_vision(info: &serde_json::Value) -> bool {
    let Some(colors) = info
        .get("item")
        .and_then(|item| item.get("media_stream"))
        .and_then(|m| m.get("color_range_type"))
    else {
        return false;
    };
    let marked = |v: &serde_json::Value| {
        v.as_str()
            .is_some_and(|s| s.eq_ignore_ascii_case("dolbyvision"))
    };
    match colors {
        serde_json::Value::Array(list) => list.iter().any(marked),
        other => marked(other),
    }
}

/// 从「字符串或字符串数组」里取第一个非空值。
pub(crate) fn first_string(value: Option<&serde_json::Value>) -> Option<String> {
    let value = value?;

    if let Some(text) = value.as_str() {
        return (!text.is_empty()).then(|| text.to_string());
    }

    value
        .as_array()?
        .iter()
        .filter_map(|item| item.as_str())
        .find(|text| !text.is_empty())
        .map(|text| text.to_string())
}

impl MediaSource for FnOsSource {
    fn kind(&self) -> &'static str {
        "fnos"
    }

    fn name(&self) -> &str {
        &self.name
    }

    fn login(&mut self) -> Result<()> {
        FnOsSource::login(self)
    }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        FnOsSource::libraries(self)
    }

    fn counts(&self) -> Result<crate::stats::SourceCounts> {
        FnOsSource::counts(self)
    }

    fn items(
        &self,
        library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        FnOsSource::items(self, library_id, page, page_size, query)
    }

    fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        FnOsSource::children(self, parent_id, page, page_size, query)
    }

    fn genres(&self, scope_id: &str) -> Result<Vec<Genre>> {
        FnOsSource::genres(self, scope_id)
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        FnOsSource::search(self, query)
    }

    fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        FnOsSource::item_detail(self, item_id)
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        FnOsSource::records(self)
    }

    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        FnOsSource::report_progress(self, item_id, position, duration)
    }

    fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        FnOsSource::report_stopped(self, item_id, position, duration)
    }

    fn set_favorite(&self, item_id: &str, favorite: bool) -> Result<()> {
        FnOsSource::set_favorite(self, item_id, favorite)
    }

    fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        FnOsSource::favorites(self, page, page_size)
    }

    fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        FnOsSource::set_watched(self, item_id, watched)
    }

    fn remove_play_record(&self, item_id: &str) -> Result<()> {
        FnOsSource::remove_play_record(self, item_id)
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        FnOsSource::play_source(self, item_id)
    }

    fn media_info(&self, item_id: &str) -> Result<MediaInfo> {
        FnOsSource::media_info(self, item_id)
    }

    fn people(&self, item_id: &str) -> Result<Vec<Person>> {
        FnOsSource::people(self, item_id)
    }

    fn person_works(&self, person_id: &str) -> Result<Vec<MediaItem>> {
        FnOsSource::person_works(self, person_id)
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        FnOsSource::image_source(self, path)
    }

    fn image_source_sized(&self, path: &str, width: u32) -> Result<ImageSource> {
        FnOsSource::image_source_sized(self, path, width)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn source() -> FnOsSource {
        FnOsSource::new(
            "fnos-1".into(),
            "test".into(),
            "http://127.0.0.1:1".into(),
            "u".into(),
            "p".into(),
            String::new(),
        )
    }

    fn seed(source: &FnOsSource, item: &str) {
        let mut cache = source.play_cache.lock().unwrap();
        cache.item = item.to_string();
        cache.ready = true;
        cache.info = Some(serde_json::json!({ "ts": 10 }));
        cache.stream = Some(serde_json::json!({}));
        cache.at = Some(Instant::now());
    }

    /// 用指定的 /play/info 与 /stream 应答播种 play_payload 的短缓存。
    fn seed_payload(
        source: &FnOsSource,
        item: &str,
        info: serde_json::Value,
        stream: serde_json::Value,
    ) {
        let mut cache = source.play_cache.lock().unwrap();
        cache.item = item.to_string();
        cache.ready = true;
        cache.info = Some(info);
        cache.stream = Some(stream);
        cache.at = Some(Instant::now());
    }

    /// item 详情的 genres：字符串名字数组直接用，空串丢弃；
    /// 字段缺失或不是数组就是空——不造假数据。
    #[test]
    fn detail_genres_accepts_names_and_leaves_missing_empty() {
        let source = source();
        let raw = serde_json::json!(["Drama", "Sci-Fi"]);
        assert_eq!(
            source.detail_genres(Some(&raw)),
            vec!["Drama".to_string(), "Sci-Fi".to_string()]
        );
        let raw = serde_json::json!(["Drama", ""]);
        assert_eq!(source.detail_genres(Some(&raw)), vec!["Drama".to_string()]);
        assert!(source.detail_genres(None).is_empty());
        assert!(source
            .detail_genres(Some(&serde_json::json!("Drama")))
            .is_empty());
        assert!(source.detail_genres(Some(&serde_json::json!([]))).is_empty());
    }

    /// 回写进度之后，`play_payload` 里那份「播放前的 ts」必须作废：
    /// 否则关窗后 10 秒内回详情，续播点还是旧的。
    #[test]
    fn report_progress_clears_the_play_cache_for_that_item() {
        let source = source();
        seed(&source, "ep1");
        source.invalidate_play_cache("ep1");

        let cache = source.play_cache.lock().unwrap();
        assert!(cache.item.is_empty(), "同一部片的缓存应被清掉");
        assert!(!cache.ready);
    }

    /// `report_stopped` 标已看的阈值：≥90% 才算看完；时长未知不猜。
    #[test]
    fn finished_threshold_only_marks_near_the_end() {
        assert!(FnOsSource::finished(100, 100), "播完必须算");
        assert!(FnOsSource::finished(90, 100), "90% 算看完");
        assert!(!FnOsSource::finished(89, 100), "89% 不算");
        assert!(!FnOsSource::finished(50, 100));
        assert!(!FnOsSource::finished(0, 100));
        assert!(!FnOsSource::finished(-5, 100));
        assert!(!FnOsSource::finished(100, 0), "时长未知不猜");
        assert!(!FnOsSource::finished(100, -1));
    }

    /// 别的片正在播时清缓存，不能把它的数据一起丢了。
    #[test]
    fn invalidating_one_item_keeps_another_items_cache() {
        let source = source();
        seed(&source, "ep2");
        source.invalidate_play_cache("ep1");

        let cache = source.play_cache.lock().unwrap();
        assert_eq!(cache.item, "ep2");
        assert!(cache.ready);
    }

    /// 重播 / 切回同一部片：`/play/info` 要重新取（续播点 ts 会变），但
    /// `/stream` 的轨道 / DV / 片长不变，直接命中 media_guid 缓存。
    #[test]
    fn stream_cache_is_reused_when_only_play_info_is_refetched() {
        let info = |ts: i64| {
            serde_json::json!({
                "code": 0,
                "msg": null,
                "data": {
                    "media_guid": "m1",
                    "ts": ts,
                    "item": { "title": "片", "duration": 100 }
                }
            })
            .to_string()
        };
        let stream = serde_json::json!({
            "code": 0,
            "msg": null,
            "data": {
                "video_stream": {
                    "codec_name": "hevc",
                    "resolution_type": "4k",
                    "color_range_type": "HDR10",
                    "dv_profile": 8,
                    "duration": 100
                },
                "audio_streams": [{
                    "guid": "a1",
                    "language": "zh",
                    "codec_name": "aac",
                    "profile": "LC",
                    "channels": 2,
                    "is_default": 1
                }],
                "subtitle_streams": []
            }
        })
        .to_string();
        let (address, rx) = mock_server(vec![
            ("200 OK", info(10)),
            ("200 OK", stream),
            ("200 OK", info(42)),
        ]);
        let mut src = source();
        src.base = format!("http://{address}");
        src.auth.set("test-token".into());

        let first = src.play_source("ep1").unwrap();
        assert_eq!(first.position_seconds, 10);
        assert_eq!(first.dv_profile, Some(8));
        assert_eq!(first.audio_streams.len(), 1);

        src.invalidate_play_cache("ep1");
        let second = src.play_source("ep1").unwrap();
        assert_eq!(second.position_seconds, 42, "续播点必须取新的 play/info");
        assert_eq!(second.dv_profile, Some(8), "轨道 / DV 信息来自缓存");
        assert_eq!(second.audio_streams.len(), 1);

        let requests = wait_requests(rx);
        assert_eq!(requests.len(), 3, "第二次只发 /play/info，不再发 /stream");
        assert!(requests[0].starts_with("POST /v/api/v1/play/info "));
        assert!(requests[1].starts_with("POST /v/api/v1/stream "));
        assert!(requests[2].starts_with("POST /v/api/v1/play/info "));
    }

    /// 播放记录补剧集 id 要逐季查 `/item/<季>`；查过一次后缓存命中，
    /// 再次拉记录只发 `/play/list`。
    #[test]
    fn records_caches_season_to_series_mapping() {
        let play_list = serde_json::json!({
            "code": 0,
            "msg": null,
            "data": [{
                "guid": "ep1",
                "title": "第 1 集",
                "type": "Episode",
                "parent_guid": "season-1",
                "ts": 30,
                "duration": 100
            }]
        })
        .to_string();
        let season = serde_json::json!({
            "code": 0,
            "msg": null,
            "data": {
                "guid": "season-1",
                "title": "第 1 季",
                "type": "Season",
                "parent_guid": "series-1"
            }
        })
        .to_string();
        let (address, rx) = mock_server(vec![
            ("200 OK", play_list.clone()),
            ("200 OK", season),
            ("200 OK", play_list),
        ]);
        let mut src = source();
        src.base = format!("http://{address}");
        src.auth.set("test-token".into());

        let first = src.records().unwrap();
        assert_eq!(first[0].series_id.as_deref(), Some("series-1"));
        let second = src.records().unwrap();
        assert_eq!(second[0].series_id.as_deref(), Some("series-1"));

        let requests = wait_requests(rx);
        assert_eq!(requests.len(), 3, "第二次记录只发 /play/list");
        assert!(requests[0].starts_with("GET /v/api/v1/play/list "));
        assert!(requests[1].starts_with("GET /v/api/v1/item/season-1 "));
        assert!(requests[2].starts_with("GET /v/api/v1/play/list "));
    }

    /// 季详情自带 parent_guid：顺手记下季→剧，也把 series_id / season_name
    /// 填进 MediaDetail，后续记录补全不用再查一次。
    #[test]
    fn season_detail_remembers_its_series_and_fills_hierarchy_fields() {
        let season = serde_json::json!({
            "code": 0,
            "msg": null,
            "data": {
                "guid": "season-1",
                "title": "第 1 季",
                "type": "Season",
                "parent_guid": "series-1"
            }
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", season)]);
        let mut src = source();
        src.base = format!("http://{address}");
        src.auth.set("test-token".into());

        let detail = src.item_detail("season-1").unwrap();
        assert_eq!(detail.kind, MediaKind::Season);
        assert_eq!(detail.series_id.as_deref(), Some("series-1"));
        assert_eq!(detail.season_name.as_deref(), Some("第 1 季"));
        assert_eq!(
            src.cached_series_for_season("season-1").as_deref(),
            Some("series-1")
        );
        let requests = wait_requests(rx);
        assert_eq!(requests.len(), 1);
        assert!(requests[0].starts_with("GET /v/api/v1/item/season-1 "));
    }

    /// 短剧的 `play/info` 只给 `duration=0`，片长在 `/stream` 里：
    /// 不回退的话「资源」卡进度恒为 0，永远显示「未看」。
    #[test]
    fn duration_falls_back_to_the_video_stream() {
        assert_eq!(pick_duration(Some(0), Some(166)), 166);
        assert_eq!(pick_duration(None, Some(166)), 166);
        assert_eq!(pick_duration(Some(7519), Some(166)), 7519);
        assert_eq!(pick_duration(Some(0), None), 0);
        assert_eq!(pick_duration(Some(-5), Some(-1)), 0);
    }

    // —— DV 字段交叉兜底与面板口径 ——
    //
    // 实证（「清除帮派」）：条目级 media_stream 给 ["DolbyVision","HDR10"]，
    // /stream 的 video_stream 却给 dv_profile=0 + color_range_type="HDR10"；
    // 字段整体缺失时旧逻辑还把色彩范围默填成 "SDR"，DV 片在面板上成了 SDR。

    /// /stream 的 dv_profile 缺失 / 为 0 时用条目级 DV 标记兜底：DV 标志进
    /// PlaySource（播放端起播前定软解 / 远端探测），profile 号仍以 /stream 为准。
    #[test]
    fn play_source_cross_checks_item_level_dv_flag() {
        let source = source();
        seed_payload(
            &source,
            "item1",
            serde_json::json!({
                "media_guid": "m1",
                "item": { "media_stream": { "color_range_type": ["DolbyVision", "HDR10"] } },
            }),
            serde_json::json!({
                "video_stream": {
                    "codec_name": "hevc",
                    "dv_profile": 0,
                    "color_range_type": "HDR10",
                    "resolution_type": "4k",
                },
            }),
        );
        let play = source.play_source("item1").unwrap();
        assert!(play.dolby_vision, "条目级 DV 标记要兜进播放源");
        assert_eq!(play.dv_profile, None, "profile 以 /stream 为准，0 保持 None");

        // /stream 正常给 dv_profile=5：标志与 profile 都走 /stream，不受条目级影响。
        seed_payload(
            &source,
            "item2",
            serde_json::json!({ "media_guid": "m2" }),
            serde_json::json!({
                "video_stream": { "dv_profile": 5, "color_range_type": "DolbyVision" },
            }),
        );
        let play = source.play_source("item2").unwrap();
        assert!(play.dolby_vision);
        assert_eq!(play.dv_profile, Some(5));

        // 两级都没有 DV 标记：不造假。
        seed_payload(
            &source,
            "item3",
            serde_json::json!({
                "media_guid": "m3",
                "item": { "media_stream": { "color_range_type": ["HDR10"] } },
            }),
            serde_json::json!({
                "video_stream": { "dv_profile": 0, "color_range_type": "HDR10" },
            }),
        );
        let play = source.play_source("item3").unwrap();
        assert!(!play.dolby_vision);
        assert_eq!(play.dv_profile, None);
    }

    /// 面板口径：/stream 的 color_range_type 缺失时不静默默填 "SDR"（留 None，
    /// 面板按「播放源标记 → DV 标志 → 未提供 + 警告行」回退）；条目级 DV 标记
    /// 为真时 VideoInfo.dolby_vision 置上，「Dolby Vision」呈现不再被默认值堵死。
    #[test]
    fn media_info_does_not_default_missing_color_range_to_sdr() {
        let source = source();
        // /stream 缺 color_range_type / dv_profile，条目级是 DV。
        seed_payload(
            &source,
            "item1",
            serde_json::json!({
                "item": { "media_stream": { "color_range_type": ["DolbyVision", "HDR10"] } },
            }),
            serde_json::json!({
                "video_stream": {
                    "codec_name": "hevc",
                    "width": 3840,
                    "height": 2160,
                    "resolution_type": "4k",
                },
            }),
        );
        let info = source.media_info("item1").unwrap();
        let video = info.video.unwrap();
        assert_eq!(video.color_range, None, "字段缺失不许默填 SDR");
        assert!(video.dolby_vision, "条目级 DV 标记要进面板数据");
        assert_eq!(video.title.as_deref(), Some("4k"), "色彩缺失时标题只剩分辨率");

        // /stream 照常给色彩：照用，DV 标志也不凭空置上。
        seed_payload(
            &source,
            "item2",
            serde_json::json!({}),
            serde_json::json!({
                "video_stream": {
                    "dv_profile": 0,
                    "color_range_type": "HDR10",
                    "resolution_type": "4k",
                },
            }),
        );
        let info = source.media_info("item2").unwrap();
        let video = info.video.unwrap();
        assert_eq!(video.color_range.as_deref(), Some("HDR10"));
        assert!(!video.dolby_vision);

        // 两级都没有：色彩与 DV 标志都空——面板显示「未提供」+ 警告行，不造假。
        seed_payload(
            &source,
            "item3",
            serde_json::json!({}),
            serde_json::json!({ "video_stream": { "codec_name": "hevc" } }),
        );
        let info = source.media_info("item3").unwrap();
        let video = info.video.unwrap();
        assert_eq!(video.color_range, None);
        assert!(!video.dolby_vision);
    }

    /// item_level_dolby_vision：飞牛字段形状不稳定（数组 / 字符串 / null），
    /// 大小写不敏感；缺字段一律 false。
    #[test]
    fn item_level_dolby_vision_handles_unstable_shapes() {
        assert!(item_level_dolby_vision(&serde_json::json!({
            "item": { "media_stream": { "color_range_type": ["DolbyVision", "HDR10"] } }
        })));
        assert!(item_level_dolby_vision(&serde_json::json!({
            "item": { "media_stream": { "color_range_type": "dolbyvision" } }
        })));
        assert!(!item_level_dolby_vision(&serde_json::json!({
            "item": { "media_stream": { "color_range_type": ["HDR10", "SDR"] } }
        })));
        assert!(!item_level_dolby_vision(&serde_json::json!({
            "item": { "media_stream": { "color_range_type": null } }
        })));
        assert!(!item_level_dolby_vision(&serde_json::json!({
            "item": { "media_stream": {} }
        })));
        assert!(!item_level_dolby_vision(&serde_json::json!({})));
        assert!(!item_level_dolby_vision(&serde_json::Value::Null));
    }

    /// 飞牛列表的 `watched` 透传到 `is_watched`（选集「已看」角标靠它）；
    /// 字段缺失（源不给）时是 None，不能误判成已看 / 未看。
    #[test]
    fn watched_flag_maps_to_is_watched() {
        let dto: ItemDto =
            serde_json::from_str(r#"{"guid":"g1","title":"T","watched":1}"#).unwrap();
        assert_eq!(source().map_item(dto).is_watched, Some(true));

        let dto: ItemDto =
            serde_json::from_str(r#"{"guid":"g2","title":"T","watched":0}"#).unwrap();
        assert_eq!(source().map_item(dto).is_watched, Some(false));

        let dto: ItemDto = serde_json::from_str(r#"{"guid":"g3","title":"T"}"#).unwrap();
        assert_eq!(source().map_item(dto).is_watched, None);
    }

    // —— 季集专用接口 `GET /episode/list/<guid>` ——

    /// 读一条完整的 HTTP 请求（请求行 + 头 + 按 Content-Length 读体）。
    fn read_http_request(stream: &mut std::net::TcpStream) -> String {
        use std::io::Read;
        let mut buf = Vec::new();
        let mut chunk = [0u8; 4096];
        loop {
            let Some(head_end) = buf.windows(4).position(|w| w == b"\r\n\r\n") else {
                let n = stream.read(&mut chunk).unwrap();
                assert!(n > 0, "请求没读完连接就断了");
                buf.extend_from_slice(&chunk[..n]);
                continue;
            };
            let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
            let content_length = head
                .lines()
                .filter_map(|line| line.split_once(':'))
                .find(|(k, _)| k.trim().eq_ignore_ascii_case("content-length"))
                .and_then(|(_, v)| v.trim().parse::<usize>().ok())
                .unwrap_or(0);
            while buf.len() < head_end + 4 + content_length {
                let n = stream.read(&mut chunk).unwrap();
                assert!(n > 0, "请求体没读完连接就断了");
                buf.extend_from_slice(&chunk[..n]);
            }
            return String::from_utf8_lossy(&buf).into_owned();
        }
    }

    /// 最小 HTTP 服务器：按脚本依次应答，返回收到的全部请求。
    /// 脚本用完还来请求 / 请求数不够都会让 `recv_timeout` 报错，不会挂死测试。
    fn mock_server(
        responses: Vec<(&'static str, String)>,
    ) -> (std::net::SocketAddr, std::sync::mpsc::Receiver<Vec<String>>) {
        use std::io::Write;
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let mut requests = Vec::new();
            for (status, body) in responses {
                let (mut stream, _) = listener.accept().unwrap();
                requests.push(read_http_request(&mut stream));
                write!(
                    stream,
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                    body.len(),
                    body
                )
                .unwrap();
                let _ = stream.flush();
            }
            let _ = tx.send(requests);
        });
        (address, rx)
    }

    fn wait_requests(rx: std::sync::mpsc::Receiver<Vec<String>>) -> Vec<String> {
        rx.recv_timeout(std::time::Duration::from_secs(10))
            .expect("mock 服务器在时限内没有跑完脚本")
    }

    // —— 鉴权失败自愈：飞牛的回法是 HTTP 200 + 信封 code == -2，不是 401 ——
    //
    // token 被同 DeviceId 重登顶掉后（定制服务端实测会
    // 轮换），飞牛侧表现为 `/item/list` 等接口回 `code: -2`（Auth Failed，
    // docs/FNOS-API.md §8）。自愈状态机见 [`crate::sources::auth`]。

    /// 有状态的 mock 服务器：`/login` 按次序发 token；业务端点只认当前
    /// 有效 token（旧 token → HTTP 200 + 信封 `code: -2`），模拟「同
    /// DeviceId 重登顶掉旧 token」的服务端行为。`relogin_ok = false` 时
    /// 第二次登录也回 -2（重登失败路径）；第三次及以后的登录一律 500
    /// （客户端若陷入登录风暴在此截断）。
    fn fnos_rotating_mock(
        relogin_ok: bool,
    ) -> (
        String,
        std::sync::Arc<std::sync::Mutex<String>>,
        std::sync::Arc<std::sync::Mutex<Vec<String>>>,
    ) {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::sync::Mutex;

        let valid = std::sync::Arc::new(Mutex::new(String::new()));
        let requests = std::sync::Arc::new(Mutex::new(Vec::new()));
        let mock_valid = std::sync::Arc::clone(&valid);
        let mock_requests = std::sync::Arc::clone(&requests);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = format!("http://{}", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            let mut logins = 0usize;
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { break };
                let mut request = Vec::new();
                let mut buffer = [0_u8; 1024];
                // 先读完整请求头（\r\n\r\n 分界），再按 Content-Length 把体读完
                //（登录与 /item/list 都是 POST，带体）。
                let mut header_end = None;
                let mut content_length = 0usize;
                loop {
                    let Ok(read) = stream.read(&mut buffer) else { break };
                    if read == 0 {
                        break;
                    }
                    request.extend_from_slice(&buffer[..read]);
                    if let Some(end) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = Some(end);
                        let headers = String::from_utf8_lossy(&request[..end]).into_owned();
                        content_length = headers
                            .lines()
                            .find_map(|line| {
                                let (name, value) = line.split_once(':')?;
                                name.eq_ignore_ascii_case("content-length")
                                    .then(|| value.trim().parse::<usize>().unwrap_or(0))
                            })
                            .unwrap_or(0);
                        break;
                    }
                }
                if let Some(end) = header_end {
                    while request.len() < end + 4 + content_length {
                        let Ok(read) = stream.read(&mut buffer) else { break };
                        if read == 0 {
                            break;
                        }
                        request.extend_from_slice(&buffer[..read]);
                    }
                }
                let text = String::from_utf8_lossy(&request).into_owned();
                let first_line = text.lines().next().unwrap_or_default().to_string();
                let headers = header_end
                    .map(|end| String::from_utf8_lossy(&request[..end]).into_owned())
                    .unwrap_or_default();
                mock_requests.lock().unwrap().push(text);

                let (status, body) = if first_line.contains("/v/api/v1/login") {
                    logins += 1;
                    match logins {
                        1 => {
                            *mock_valid.lock().unwrap() = "old-token".into();
                            (
                                "200 OK",
                                r#"{"code":0,"msg":null,"data":{"token":"old-token"}}"#
                                    .to_string(),
                            )
                        }
                        2 if relogin_ok => {
                            *mock_valid.lock().unwrap() = "new-token".into();
                            (
                                "200 OK",
                                r#"{"code":0,"msg":null,"data":{"token":"new-token"}}"#
                                    .to_string(),
                            )
                        }
                        // 重登也失败：登录请求本身回 -2（账号被吊销等）。
                        2 => (
                            "200 OK",
                            r#"{"code":-2,"msg":"Auth Failed","data":null}"#.to_string(),
                        ),
                        _ => (
                            "500 Internal Server Error",
                            r#"{"code":-1,"msg":"login budget exhausted","data":null}"#
                                .to_string(),
                        ),
                    }
                } else {
                    // 飞牛的 token 直接放 `Authorization` 头（无 scheme 前缀）。
                    let presented = headers
                        .lines()
                        .find_map(|line| {
                            let (name, value) = line.split_once(':')?;
                            name.eq_ignore_ascii_case("authorization")
                                .then(|| value.trim().to_string())
                        })
                        .unwrap_or_default();
                    if presented == *mock_valid.lock().unwrap() {
                        (
                            "200 OK",
                            r#"{"code":0,"msg":null,"data":{"total":7}}"#.to_string(),
                        )
                    } else {
                        (
                            "200 OK",
                            r#"{"code":-2,"msg":"Auth Failed","data":null}"#.to_string(),
                        )
                    }
                };
                let _ = write!(
                    stream,
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.flush();
            }
        });
        (address, valid, requests)
    }

    /// 数一数收到的请求里有几次登录。
    fn count_logins(requests: &[String]) -> usize {
        requests
            .iter()
            .filter(|text| text.contains("/v/api/v1/login"))
            .count()
    }

    /// token 被顶掉后飞牛回 HTTP 200 + 信封 -2（不是 401）：同样触发一次
    /// 重登并重发；重登成功后 token 前进，后续请求不再 401/-2。
    #[test]
    fn fnos_auth_envelope_triggers_one_relogin_and_retries() {
        let (address, valid, requests) = fnos_rotating_mock(true);
        let mut src = FnOsSource::new(
            "fnos-1".into(),
            "test".into(),
            address,
            "tester".into(),
            "secret".into(),
            String::new(),
        );
        src.login().unwrap();
        assert_eq!(src.auth.token().as_deref(), Some("old-token"));

        // 模拟别的实例同 DeviceId 重新登录：服务器轮换 token、旧 token 作废。
        *valid.lock().unwrap() = "rotated-by-someone-else".into();

        // 旧 token 必然吃 -2（mock 只认当前有效 token），成功只可能来自
        // 自动重登 + 重试。counts = Movie + TV 各一次统计请求。
        let counts = src.counts().unwrap();
        assert_eq!(counts.movies, Some(7));
        assert_eq!(counts.series, Some(7));
        assert_eq!(src.auth.token().as_deref(), Some("new-token"));

        let lines = requests.lock().unwrap().clone();
        assert_eq!(
            count_logins(&lines),
            2,
            "初次登录 + 一次重登，不能再多：{lines:?}"
        );
        // /item/list 共 3 次：Movie 首请求（-2）+ 新 token 重发 + TV 请求
        //（token 已前进，一次过）。
        let item_lists = lines
            .iter()
            .filter(|text| text.contains("/item/list"))
            .count();
        assert_eq!(item_lists, 3, "首请求 -2 + 重发 + 第二次统计");
    }

    /// 重登仍回 -2（账号被吊销类）：错误原样上抛，登录数停在 2
    /// （初次 + 一次失败的重登），不会陷入登录风暴。
    #[test]
    fn fnos_failed_relogin_surfaces_without_a_login_storm() {
        let (address, valid, requests) = fnos_rotating_mock(false);
        let mut src = FnOsSource::new(
            "fnos-1".into(),
            "test".into(),
            address,
            "tester".into(),
            "secret".into(),
            String::new(),
        );
        src.login().unwrap();
        *valid.lock().unwrap() = "rotated-by-someone-else".into();

        let err = src.counts().unwrap_err().to_string();
        assert!(err.contains("Auth Failed"), "重登失败应原样上抛：{err}");
        assert_eq!(
            count_logins(&requests.lock().unwrap()),
            2,
            "重登失败后不再发起新一轮登录"
        );
    }

    /// 季集专用接口的固定 fixture（data 直接是数组的实测形态）。
    /// 逐字段核对映射：watched / ts 进度 / 集号 / 父季 / 海报 / 分辨率一个不能丢。
    #[test]
    fn season_episodes_fixture_maps_every_field_the_ui_needs() {
        let envelope = serde_json::json!({
            "code": 0,
            "msg": null,
            "data": [
                {
                    "guid": "ep-1",
                    "title": "第 1 集",
                    "type": "Episode",
                    "parent_guid": "season-1",
                    "season_number": 1,
                    "episode_number": 1,
                    "poster": "/p/ep1.jpg",
                    "duration": 2700,
                    "watched": 1,
                    "watched_ts": 1700000000,
                    "is_favorite": 0,
                    "overview": "简介",
                    "media_stream": { "resolutions": ["1080p"] },
                    "release_date": "2024-01-01",
                    "air_date": "2024-01-02"
                },
                {
                    "guid": "ep-2",
                    "title": "第 2 集",
                    "type": "Episode",
                    "parent_guid": "season-1",
                    "season_number": 1,
                    "episode_number": 2,
                    "duration": 2800,
                    "ts": 600,
                    "watched": 0,
                    "watched_ts": 0
                }
            ]
        });

        let env: ApiEnvelope<serde_json::Value> = serde_json::from_value(envelope).unwrap();
        assert_eq!(env.code, 0);
        let raw = env.data.unwrap();
        let raw = raw.as_array().unwrap();
        let list: Vec<ItemDto> = raw
            .iter()
            .map(|v| serde_json::from_value(v.clone()).unwrap())
            .collect();
        assert!(season_list_consistent(&list, "season-1"));

        let src = source();
        let items: Vec<MediaItem> = list.into_iter().map(|d| src.map_item(d)).collect();

        let first = &items[0];
        assert_eq!(first.id, "ep-1");
        assert_eq!(first.kind, MediaKind::Episode);
        assert_eq!(first.parent_id.as_deref(), Some("season-1"));
        assert_eq!(first.episode_number, Some(1));
        assert_eq!(first.season_number, Some(1));
        assert_eq!(first.is_watched, Some(true));
        assert!((first.progress - 1.0).abs() < f64::EPSILON, "已看且无 ts 时进度为 1");
        assert_eq!(first.poster_path.as_deref(), Some("/p/ep1.jpg"));
        assert_eq!(first.resolution.as_deref(), Some("1080p"));
        assert_eq!(first.year, Some(2024));
        assert_eq!(first.last_played, Some(1700000000));
        assert_eq!(first.overview.as_deref(), Some("简介"));

        let second = &items[1];
        assert_eq!(second.is_watched, Some(false));
        let expected = 600.0 / 2800.0;
        assert!(
            (second.progress - expected).abs() < 1e-9,
            "续播进度 = ts / duration"
        );
        assert_eq!(second.last_played, None, "watched_ts=0 不算上次播放时间");
    }

    /// 形状校验：只有「全是这一季的集」才用专用结果。空列表、类型不符、
    /// parent_guid 指向别处（给剧集 guid 拿回整部剧的集）都判不一致。
    #[test]
    fn season_list_consistency_rejects_shapes_that_are_not_one_season() {
        let ep = |guid: &str, ty: Option<&str>, parent: Option<&str>| {
            let mut value = serde_json::json!({ "guid": guid, "title": "E" });
            if let Some(ty) = ty {
                value["type"] = serde_json::json!(ty);
            }
            if let Some(parent) = parent {
                value["parent_guid"] = serde_json::json!(parent);
            }
            serde_json::from_value::<ItemDto>(value).unwrap()
        };

        assert!(!season_list_consistent(&[], "season-1"), "空列表回退");
        assert!(
            !season_list_consistent(&[ep("e1", Some("Episode"), Some("season-2"))], "season-1"),
            "别的季的集不能混进来"
        );
        assert!(
            !season_list_consistent(&[ep("e1", Some("Season"), Some("series-1"))], "season-1"),
            "类型不是集就不认"
        );
        assert!(
            !season_list_consistent(&[ep("e1", Some("Episode"), None)], "season-1"),
            "缺 parent_guid 无法核对归属，宁可回退"
        );
        assert!(season_list_consistent(
            &[
                ep("e1", Some("Episode"), Some("season-1")),
                ep("e2", Some("Episode"), Some("season-1")),
            ],
            "season-1"
        ));
    }

    /// 季 guid 的 children 走专用接口：一次返回整季，请求带签名头。
    #[test]
    fn children_uses_the_dedicated_endpoint_for_seasons() {
        let body = serde_json::json!({
            "code": 0,
            "data": [
                { "guid": "ep-1", "title": "第 1 集", "type": "Episode", "parent_guid": "season-1", "episode_number": 1 },
                { "guid": "ep-2", "title": "第 2 集", "type": "Episode", "parent_guid": "season-1", "episode_number": 2 }
            ]
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", body)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.auth.set("test-token".into());

        let paged = src
            .children("season-1", 1, 80, &ListQuery::default())
            .unwrap();
        let requests = wait_requests(rx);

        assert_eq!(paged.items.len(), 2);
        assert_eq!(paged.total, 2, "total 用响应条数");
        assert_eq!(paged.page, 1);
        assert_eq!(paged.page_size, 80, "page_size 回显请求值");
        assert!(requests[0].starts_with("GET /v/api/v1/episode/list/season-1 "));
        // reqwest 上线文头名是小写；签名头必须在（老固件 404 之外还要能过 authx 校验）。
        assert!(requests[0].contains("authorization: test-token"));
        assert!(requests[0].contains("authx: nonce="));
    }

    /// 端点不存在（老固件 404）时回退通用 `/item/list`，并且记住这个
    /// guid 不是季：第二次 children 不再探测专用接口。
    #[test]
    fn children_falls_back_to_item_list_and_stops_probing() {
        let generic = serde_json::json!({
            "code": 0,
            "data": {
                "total": 2,
                "list": [
                    { "guid": "s1", "title": "第 1 季", "type": "Season" },
                    { "guid": "s2", "title": "第 2 季", "type": "Season" }
                ]
            }
        })
        .to_string();
        let (address, rx) = mock_server(vec![
            ("404 Not Found", "<html>not found</html>".to_string()),
            ("200 OK", generic.clone()),
            ("200 OK", generic),
        ]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.auth.set("test-token".into());

        let paged = src
            .children("series-9", 1, 80, &ListQuery::default())
            .unwrap();
        assert_eq!(paged.items.len(), 2);
        assert_eq!(paged.items[0].kind, MediaKind::Season);

        // 第二次直接走通用路径（负缓存命中，不再试专用接口）。
        let paged = src
            .children("series-9", 1, 80, &ListQuery::default())
            .unwrap();
        assert_eq!(paged.items.len(), 2);

        let requests = wait_requests(rx);
        assert_eq!(requests.len(), 3);
        assert!(requests[0].starts_with("GET /v/api/v1/episode/list/series-9 "));
        assert!(requests[1].starts_with("POST /v/api/v1/item/list "));
        assert!(requests[1].contains("\"parent_guid\":\"series-9\""));
        assert!(requests[2].starts_with("POST /v/api/v1/item/list "));
        assert!(
            !requests[2].contains("/episode/list"),
            "负缓存命中后不应再探测专用接口"
        );
    }

    /// 专用接口返回的形状不对（给剧集 guid 拿回整部剧的集）时不用它，
    /// 回退通用路径。
    #[test]
    fn children_ignores_dedicated_results_that_are_not_one_season() {
        let wrong = serde_json::json!({
            "code": 0,
            "data": [
                { "guid": "ep-1", "title": "E1", "type": "Episode", "parent_guid": "season-other" }
            ]
        })
        .to_string();
        let generic = serde_json::json!({
            "code": 0,
            "data": { "total": 1, "list": [
                { "guid": "s1", "title": "第 1 季", "type": "Season" }
            ] }
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", wrong), ("200 OK", generic)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.auth.set("test-token".into());

        let paged = src
            .children("series-9", 1, 80, &ListQuery::default())
            .unwrap();
        wait_requests(rx);

        assert_eq!(paged.items.len(), 1);
        assert_eq!(paged.items[0].kind, MediaKind::Season);
    }

    // —— 真服务器对照（联网冒烟，默认跳过，CI 不联网）——
    //
    // 用法：cargo test -p dvplayer-media --lib live_season_episodes -- --ignored --nocapture
    // 从本机 DvPlayer settings.json 读 fnos 源；凭据只进内存，不打印不落盘。
    // 用配置里真实的源 id：与用户 app 同一设备。

    /// 与 `send_with_timeout` 同认证口径的裸请求，返回响应文本与耗时。
    /// 生产 `send` 不透出原始文本，而对照要量响应大小。
    fn live_raw(
        src: &FnOsSource,
        method: Method,
        path: &str,
        body: Option<&str>,
    ) -> Result<(String, Duration)> {
        let full_path = format!("{}{}", API_PREFIX, path);
        let url = format!("{}{}", src.base, full_path);
        let mut request = src.http.request(method.clone(), &url);
        if let Some(token) = src.auth.token() {
            request = request
                .header("Authorization", &token)
                .header(
                    "authx",
                    sign(&full_path, &BTreeMap::new(), body, method.as_str()),
                );
        }
        if let Some(body) = body {
            request = request
                .header("Content-Type", "application/json")
                .body(body.to_string());
        }
        let started = Instant::now();
        let response = request.send().map_err(crate::sources::http_error)?;
        crate::sources::ensure_same_host(&response, &src.base)?;
        let text = response.text()?;
        Ok((text, started.elapsed()))
    }

    #[test]
    #[ignore = "network: needs a configured fnos source and cargo test -- --ignored"]
    fn live_season_episodes_match_the_generic_path() {
        let home = std::env::var("HOME").expect("HOME");
        let settings = std::fs::read_to_string(format!(
            "{home}/Library/Application Support/DvPlayer/settings.json"
        ))
        .expect("读不到 settings.json");
        let value: serde_json::Value = serde_json::from_str(&settings).unwrap();
        let source = value["sources"]
            .as_array()
            .unwrap()
            .iter()
            .find(|s| s["kind"] == "fnos")
            .expect("settings 里没有 fnos 源")
            .clone();

        let mut src = FnOsSource::new(
            source["id"].as_str().unwrap_or("live-probe").to_string(),
            "live".into(),
            source["base"].as_str().unwrap_or_default().to_string(),
            source["username"].as_str().unwrap_or_default().to_string(),
            source["password"].as_str().unwrap_or_default().to_string(),
            source["proxy"].as_str().unwrap_or_default().to_string(),
        );
        src.login().expect("登录失败");
        println!("登录成功：{}", src.name);

        // 扫库找季集最多的季；顺带找 ≥200 集的季；记下所有季候选。
        let libraries = src.libraries().expect("libraries");
        let mut best: Option<(String, String, i64)> = None; // (series, season, total)
        let mut big: Option<(String, String, i64)> = None;
        let mut candidates: Vec<(String, String, i64)> = Vec::new();
        let mut series_scanned = 0;
        'libs: for library in &libraries {
            for page in 1..=5 {
                let paged = match src.items(&library.id, page, 60, &ListQuery::default()) {
                    Ok(p) => p,
                    Err(_) => break,
                };
                for item in &paged.items {
                    if item.kind != MediaKind::Series || series_scanned >= 30 {
                        continue;
                    }
                    series_scanned += 1;
                    let seasons = match src.children(&item.id, 1, 60, &ListQuery::default()) {
                        Ok(s) => s,
                        Err(_) => continue,
                    };
                    for season in &seasons.items {
                        if season.kind != MediaKind::Season {
                            continue;
                        }
                        let probe = match src.list_items(
                            "parent_guid",
                            &season.id,
                            1,
                            1,
                            &ListQuery::default(),
                        ) {
                            Ok(p) => p,
                            Err(_) => continue,
                        };
                        let candidate = (item.id.clone(), season.id.clone(), probe.total);
                        if best.as_ref().is_none_or(|b| probe.total > b.2) {
                            best = Some(candidate.clone());
                        }
                        if probe.total >= 200 && big.is_none() {
                            big = Some(candidate.clone());
                        }
                        candidates.push(candidate);
                    }
                    if series_scanned >= 30 {
                        break 'libs;
                    }
                }
                if !paged.has_more() {
                    break;
                }
            }
        }
        let best = best.expect("所有库里都没找到带季的剧集");
        println!(
            "扫描 {} 部剧；最大季：series={} season={} 共 {} 集",
            series_scanned, best.0, best.1, best.2
        );

        live_compare_season(&src, &best.0, &best.1);

        let mut compared: HashSet<String> = HashSet::from([best.1.clone()]);
        if let Some((s, sn, total)) = big.filter(|b| {
            (b.0.as_str(), b.1.as_str()) != (best.0.as_str(), best.1.as_str())
        }) {
            println!("—— ≥200 集大季（{total} 集）——");
            live_compare_season(&src, &s, &sn);
            compared.insert(sn);
        } else {
            println!("（没有 ≥200 集的季）");
        }

        // 有观看数据的季：前面选的最大季往往没看过（已看 / 进度全为空），
        // 逐季抽查专用接口的返回：优先拿有播放记录的季（watched / ts 的
        // 非零映射只有真数据能验证），没有就退回第一个带收藏 / 简介的季。
        let mut candidates: Vec<(String, String, i64)> = candidates
            .into_iter()
            .filter(|c| !compared.contains(&c.1))
            .collect();
        candidates.sort_by_key(|c| c.2);
        let mut tried = 0;
        let mut found = false;
        let mut fallback: Option<(String, String, i64, usize)> = None;
        for (series_guid, season_guid, total) in &candidates {
            if tried >= 40 {
                break;
            }
            tried += 1;
            let Ok(dtos) = live_dedicated_dtos(&src, season_guid) else {
                continue;
            };
            let items: Vec<MediaItem> = dtos.into_iter().map(|d| src.map_item(d)).collect();
            let playback = items
                .iter()
                .filter(|i| i.is_watched == Some(true) || i.progress > 0.0)
                .count();
            if playback > 0 {
                println!("—— 有播放记录的季（{total} 集，{playback} 集已看 / 有进度）——");
                live_compare_season(&src, series_guid, season_guid);
                found = true;
                break;
            }
            let live_count = items
                .iter()
                .filter(|i| i.is_watched == Some(true) || i.progress > 0.0 || i.is_favorite || i.overview.is_some())
                .count();
            if live_count > 0 && fallback.is_none() {
                fallback = Some((series_guid.clone(), season_guid.clone(), *total, live_count));
            }
        }
        if !found {
            if let Some((series_guid, season_guid, total, live_count)) = fallback {
                println!("—— 有收藏 / 简介的季（{total} 集，{live_count} 条带数据）——");
                live_compare_season(&src, &series_guid, &season_guid);
            } else {
                println!(
                    "（抽查了 {tried} 个季都没有已看 / 进度 / 收藏 / 简介数据；\
                     非零字段的映射由单元测试 fixture 覆盖）"
                );
            }
        }
    }

    /// 专用接口的裸取 + 解析（不计时，用于抽查季有没有观看数据）。
    fn live_dedicated_dtos(src: &FnOsSource, season_guid: &str) -> Result<Vec<ItemDto>> {
        let path = format!("/episode/list/{season_guid}");
        let (text, _) = live_raw(src, Method::GET, &path, None)?;
        let env: ApiEnvelope<serde_json::Value> =
            serde_json::from_str(&text).map_err(|e| MediaError::Api {
                code: -1,
                msg: format!("专用接口响应解析失败：{e}"),
            })?;
        if env.code != 0 {
            return Err(MediaError::Api {
                code: env.code,
                msg: env.msg.unwrap_or_else(|| "专用接口返回错误".into()),
            });
        }
        let raw = match env.data {
            Some(serde_json::Value::Array(list)) => list,
            Some(other) => other
                .get("list")
                .and_then(|v| v.as_array())
                .cloned()
                .unwrap_or_default(),
            None => Vec::new(),
        };
        Ok(raw
            .iter()
            .filter_map(|v| serde_json::from_value(v.clone()).ok())
            .collect())
    }

    /// 对一个季做「专用接口 vs 通用 /item/list（80 / 500）」三方对照：
    /// 计时、响应大小、形状校验、逐字段映射一致性。
    fn live_compare_season(src: &FnOsSource, series_guid: &str, season_guid: &str) {
        println!("季：{season_guid}（所属剧 {series_guid}）");

        // ① 专用接口：GET /episode/list/<季guid>，一次全量。
        let path = format!("/episode/list/{season_guid}");
        let (text, dedicated_ms) =
            live_raw(src, Method::GET, &path, None).expect("专用接口请求失败");
        let dedicated_bytes = text.len();
        let env: ApiEnvelope<serde_json::Value> =
            serde_json::from_str(&text).expect("专用接口响应解析失败");
        assert_eq!(env.code, 0, "专用接口 code 非零");
        let raw = match env.data {
            Some(serde_json::Value::Array(list)) => list,
            Some(other) => other
                .get("list")
                .and_then(|v| v.as_array())
                .cloned()
                .unwrap_or_default(),
            None => Vec::new(),
        };
        let dtos: Vec<ItemDto> = raw
            .iter()
            .filter_map(|v| serde_json::from_value(v.clone()).ok())
            .collect();
        assert!(!dtos.is_empty(), "专用接口返回空列表");

        // 形状校验：必须全是这一季的集（不回整部剧）。
        let types: std::collections::BTreeSet<&str> = dtos
            .iter()
            .filter_map(|d| d.item_type.as_deref())
            .collect();
        let wrong_parent = dtos
            .iter()
            .filter(|d| d.parent_guid.as_deref() != Some(season_guid))
            .count();
        println!(
            "形状：{} 条，type 分布 {:?}，parent_guid 不符 {} 条，season_list_consistent={}",
            dtos.len(),
            types,
            wrong_parent,
            season_list_consistent(&dtos, season_guid)
        );
        assert!(
            season_list_consistent(&dtos, season_guid),
            "真服务器上形状校验未通过"
        );
        let dedicated_items: Vec<MediaItem> = dtos.into_iter().map(|d| src.map_item(d)).collect();

        // ② 通用路径逐页：POST /item/list（page_size 80 / 500）。
        let (items_80, requests_80, ms_80, bytes_80) = live_generic_paginate(src, season_guid, 80);
        let (items_500, requests_500, ms_500, bytes_500) =
            live_generic_paginate(src, season_guid, 500);

        // ③ 集成路径：children(season) 应走专用接口（含形状校验）。
        let started = Instant::now();
        src.children(season_guid, 1, 80, &ListQuery::default())
            .expect("children(season)");
        let integrated_ms = started.elapsed().as_millis();

        println!(
            "耗时/大小：专用 {} 集 / 1 请求 / {} ms / {} B；通用80 {} 集 / {} 请求 / {} ms / {} B；通用500 {} 集 / {} 请求 / {} ms / {} B；集成 children {} ms",
            dedicated_items.len(),
            dedicated_ms.as_millis(),
            dedicated_bytes,
            items_80.len(),
            requests_80,
            ms_80,
            bytes_80,
            items_500.len(),
            requests_500,
            ms_500,
            bytes_500,
            integrated_ms,
        );

        // ④ 逐字段一致性：专用 vs 通用（以通用 500 为基准，覆盖最全）。
        let baseline = &items_500;
        assert_eq!(
            dedicated_items.len(),
            baseline.len(),
            "集数不一致：专用 {} vs 通用 {}",
            dedicated_items.len(),
            baseline.len()
        );
        let base_map: HashMap<&str, &MediaItem> =
            baseline.iter().map(|i| (i.id.as_str(), i)).collect();
        let mut mismatched = 0;
        for item in &dedicated_items {
            let Some(base) = base_map.get(item.id.as_str()) else {
                println!("  专用接口多出集：{} {}", item.id, item.title);
                mismatched += 1;
                continue;
            };
            let mut diffs = Vec::new();
            if item.title != base.title {
                diffs.push(format!("title {:?} vs {:?}", item.title, base.title));
            }
            if item.episode_number != base.episode_number {
                diffs.push(format!(
                    "episode_number {:?} vs {:?}",
                    item.episode_number, base.episode_number
                ));
            }
            if item.season_number != base.season_number {
                diffs.push(format!(
                    "season_number {:?} vs {:?}",
                    item.season_number, base.season_number
                ));
            }
            if item.is_watched != base.is_watched {
                diffs.push(format!(
                    "is_watched {:?} vs {:?}",
                    item.is_watched, base.is_watched
                ));
            }
            if (item.progress - base.progress).abs() > 1e-9 {
                diffs.push(format!(
                    "progress {} vs {}",
                    item.progress, base.progress
                ));
            }
            if item.is_favorite != base.is_favorite {
                diffs.push(format!(
                    "is_favorite {} vs {}",
                    item.is_favorite, base.is_favorite
                ));
            }
            if item.overview != base.overview {
                diffs.push("overview 不一致".to_string());
            }
            if item.runtime_seconds != base.runtime_seconds {
                diffs.push(format!(
                    "runtime {:?} vs {:?}",
                    item.runtime_seconds, base.runtime_seconds
                ));
            }
            if item.parent_id != base.parent_id {
                diffs.push(format!(
                    "parent_id {:?} vs {:?}",
                    item.parent_id, base.parent_id
                ));
            }
            if !diffs.is_empty() {
                mismatched += 1;
                if mismatched <= 5 {
                    println!("  集 {}（{}）字段不一致：{}", item.id, item.title, diffs.join("；"));
                }
            }
        }
        assert_eq!(mismatched, 0, "{mismatched} 集字段不一致");
        let watched = dedicated_items.iter().filter(|i| i.is_watched == Some(true)).count();
        let with_progress = dedicated_items.iter().filter(|i| i.progress > 0.0).count();
        println!(
            "逐字段比对通过（{} 集）；已看 {}、有进度 {}、收藏 {}、有简介 {}",
            dedicated_items.len(),
            watched,
            with_progress,
            dedicated_items.iter().filter(|i| i.is_favorite).count(),
            dedicated_items.iter().filter(|i| i.overview.is_some()).count(),
        );
    }

    /// 通用路径逐页取全（裸请求口径，计耗时与响应字节数）。
    fn live_generic_paginate(
        src: &FnOsSource,
        season_guid: &str,
        page_size: i32,
    ) -> (Vec<MediaItem>, u32, u128, usize) {
        #[derive(Deserialize)]
        struct ListDto {
            #[serde(default)]
            total: i64,
            #[serde(default)]
            list: Option<Vec<ItemDto>>,
        }

        let started = Instant::now();
        let mut items: Vec<MediaItem> = Vec::new();
        let mut bytes = 0usize;
        let mut requests = 0u32;
        let mut page = 1;
        let mut total = i64::MAX;
        while (items.len() as i64) < total && page <= 30 {
            let body = serde_json::json!({
                "parent_guid": season_guid,
                "page": page,
                "page_size": page_size,
            })
            .to_string();
            let (text, _) = live_raw(src, Method::POST, "/item/list", Some(&body))
                .expect("通用路径请求失败");
            requests += 1;
            bytes += text.len();
            let env: ApiEnvelope<ListDto> = serde_json::from_str(&text).expect("通用响应解析失败");
            assert_eq!(env.code, 0, "通用路径 code 非零");
            let data = env.data.expect("通用路径无 data");
            total = data.total;
            let list = data.list.unwrap_or_default();
            let got = list.len();
            items.extend(list.into_iter().map(|d| src.map_item(d)));
            if got < page_size as usize {
                break;
            }
            page += 1;
        }
        (items, requests, started.elapsed().as_millis(), bytes)
    }
}
