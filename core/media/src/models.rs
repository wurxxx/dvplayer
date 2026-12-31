use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// 条目形态。各服务器叫法不同，统一到这里。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum MediaKind {
    Unknown,
    Movie,
    Series,
    Season,
    Episode,
    Folder,
    Collection,
    Channel,
    Programme,
    Video,
}

impl Default for MediaKind {
    fn default() -> Self {
        Self::Unknown
    }
}

impl MediaKind {
    /// 从各服务器的原始字符串映射。
    pub fn from_raw(raw: &str) -> Self {
        match raw {
            "Movie" | "movie" => Self::Movie,
            "TV" | "Series" | "series" => Self::Series,
            "Season" | "season" => Self::Season,
            "Episode" | "episode" => Self::Episode,
            "Directory" | "Folder" | "folder" => Self::Folder,
            "Collection" | "collection" => Self::Collection,
            "Channel" | "channel" => Self::Channel,
            "Programme" | "programme" => Self::Programme,
            "Video" | "video" => Self::Video,
            _ => Self::Unknown,
        }
    }
}

/// 一个媒体库（飞牛叫 mediadb，Emby 叫 library）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaLibrary {
    pub id: String,
    pub title: String,
    pub source_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    #[serde(default)]
    pub category: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub item_count: Option<i64>,
}

/// 统一媒体条目。图片只存相对路径，由各源决定怎么拼。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaItem {
    /// 作品级 ID。剧集条目不得填入单集的外部 ID。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tmdb_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub imdb_id: Option<String>,
    pub id: String,
    pub title: String,
    pub kind: MediaKind,
    pub source_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub year: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub runtime_seconds: Option<u64>,
    /// 已看进度 0..1。
    #[serde(default)]
    pub progress: f64,
    #[serde(default)]
    pub is_favorite: bool,
    /// 是否已看完。支持标记的源会给（Emby `UserData.Played` / 飞牛 `watched`），
    /// 选集卡据此打「已看」标记；源不支持时是 None。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub is_watched: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub overview: Option<String>,
    /// 服务器给的分辨率标签，如 2160p / 1080p。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resolution: Option<String>,
    /// 上次观看（unix 秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_played: Option<i64>,

    // —— 剧集相关（电影/单集留空）——
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group_key: Option<String>,
    /// 季号，从 1 开始。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub season_number: Option<i32>,
    /// 集号，从 1 开始。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub episode_number: Option<i32>,
    /// 全剧集数（服务器给的总数，可能大于本地已有）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub episode_count: Option<i32>,
    /// 本地已有集数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local_episode_count: Option<i32>,
    /// 季数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub season_count: Option<i32>,
    /// 评分（0..10）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rating: Option<f64>,
    /// 上映 / 首播日期（YYYY-MM-DD）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub release_date: Option<String>,
    /// 连载状态，如 "Returning Series"。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<String>,
    /// 横版背景图（详情页顶部）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub backdrop_path: Option<String>,
    /// 只有一季时，服务器直接给出那一季的 id，能少一层请求。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub single_child_id: Option<String>,
    /// 同一部片在各源的条目，按「有进度 > 源优先级 > 分辨率」排好；第一项是自己。
    /// 只有聚合搜索会填，列表 / 详情里是空数组。
    #[serde(default)]
    pub sources: Vec<ItemSource>,
}

impl Default for MediaItem {
    fn default() -> Self {
        Self {
            tmdb_id: None,
            group_key: None,
            imdb_id: None,
            id: String::new(),
            title: String::new(),
            kind: MediaKind::Unknown,
            source_id: String::new(),
            poster_path: None,
            parent_id: None,
            parent_title: None,
            year: None,
            runtime_seconds: None,
            progress: 0.0,
            is_favorite: false,
            is_watched: None,
            overview: None,
            resolution: None,
            last_played: None,
            season_number: None,
            episode_number: None,
            episode_count: None,
            local_episode_count: None,
            season_count: None,
            rating: None,
            release_date: None,
            status: None,
            backdrop_path: None,
            single_child_id: None,
            sources: Vec::new(),
        }
    }
}

/// 同一部片在某个源里的条目（搜索结果的多来源）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ItemSource {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    #[serde(default = "default_available")]
    pub available: bool,
    /// 带源前缀的条目 id，界面用它切源。
    pub item_id: String,
    pub source_id: String,
    pub source_name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resolution: Option<String>,
    #[serde(default)]
    pub progress: f64,
}

fn default_available() -> bool {
    true
}

/// 搜索时没有响应的源。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceFailure {
    pub source_id: String,
    pub source_name: String,
    pub error: String,
}

/// 聚合搜索结果：去重后的条目 + 失败的源。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchResult {
    pub items: Vec<MediaItem>,
    /// 总是序列化：Swift 合成的 Decodable 不会用属性默认值补缺失的键。
    #[serde(default)]
    pub failed: Vec<SourceFailure>,
}

/// 各源的播放记录。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlayRecord {
    pub item_id: String,
    /// 条目自己的标题；单集可能为空（飞牛只给剧名）。
    pub title: String,
    pub source_id: String,
    /// 所属剧名，单集记录用来补出「剧名 · 第 N 集」。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub series_title: Option<String>,
    /// 单集所属那一季的 id：续播时拿它一次请求就能拼出选集列表。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_id: Option<String>,
    /// 单集所属剧集的 id：详情页和播放列表要按整部剧跨季连续排列。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub series_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub season_number: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub episode_number: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    /// 同一条记录的横版剧照（继续观看卡用，三端同图源）。
    /// 桌面端（mac / Windows）与 Android 都按这个字段取图，不再各猜一张。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub backdrop_path: Option<String>,
    pub position_seconds: u64,
    pub duration_seconds: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_played: Option<i64>,
}

impl Default for PlayRecord {
    fn default() -> Self {
        Self {
            item_id: String::new(),
            title: String::new(),
            source_id: String::new(),
            series_title: None,
            parent_id: None,
            series_id: None,
            season_number: None,
            episode_number: None,
            poster_path: None,
            backdrop_path: None,
            position_seconds: 0,
            duration_seconds: 0,
            last_played: None,
        }
    }
}

impl PlayRecord {
    pub fn progress(&self) -> f64 {
        if self.duration_seconds == 0 {
            0.0
        } else {
            (self.position_seconds as f64 / self.duration_seconds as f64).clamp(0.0, 1.0)
        }
    }
}

/// 播放时需要带上的 HTTP 头（飞牛的 Authorization 就走这里）。
/// 直播/回看节目单条目。时间是 Unix 毫秒；`play_item_id` 为可播放条目的核心 ID。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveProgramme {
    pub id: String,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    pub start_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub end_ms: Option<i64>,
    #[serde(default)]
    pub can_catchup: bool,
    #[serde(default)]
    pub is_live: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub play_item_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HttpHeader {
    pub name: String,
    pub value: String,
}

/// 音轨。切换音轨时把 guid 带回 play/stream。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AudioTrack {
    pub guid: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub language: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub profile: Option<String>,
    #[serde(default)]
    pub channels: i32,
    #[serde(default)]
    pub is_default: bool,
}

/// 字幕轨。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitleTrack {
    pub guid: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub language: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub format: Option<String>,
    #[serde(default)]
    pub is_external: bool,
    #[serde(default)]
    pub is_bitmap: bool,
    /// 外挂字幕的下载地址（服务端拼好）；请求头用 `PlaySource.headers`。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
}

/// 实际交给播放器的地址：URL + 必须带上的头。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlaySource {
    pub item_id: String,
    #[serde(default)]
    pub title: String,
    pub url: String,
    #[serde(default)]
    pub headers: Vec<HttpHeader>,
    #[serde(default)]
    pub is_direct: bool,
    /// 原盘（ISO / 蓝光目录）：界面要走挂载或 libbluray，而不是直接丢给 mpv。
    #[serde(default)]
    pub disc: bool,
    pub media_guid: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub video_guid: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub audio_guid: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub subtitle_guid: Option<String>,
    /// 续播起点（秒）。
    #[serde(default)]
    pub position_seconds: u64,
    #[serde(default)]
    pub duration_seconds: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub overview: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resolution: Option<String>,
    /// HDR10 / HDR10+ / HLG / DV，空表示 SDR。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub color_range: Option<String>,
    /// 是否 Dolby Vision（飞牛给 dv_profile > 0）。
    #[serde(default)]
    pub dolby_vision: bool,
    /// Dolby Vision 的 profile（5 / 7 / 8）；None = 源没给。
    ///
    /// 给播放端做**起播前**的 DV 决策（P5 软解、P7 / P8 的 SDR 呈现）：
    /// 网络源起播前不读码流，拿不到时播放端退回内核起播后的补判。
    /// 只认 > 0 的值：0 / 缺省视为「不是 DV」。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub dv_profile: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub video_codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub audio_codec: Option<String>,
    #[serde(default)]
    pub audio_streams: Vec<AudioTrack>,
    #[serde(default)]
    pub subtitle_streams: Vec<SubtitleTrack>,
    /// 播放请求要走这个 HTTP 代理（服务器的代理设置）；空表示直连。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub proxy: String,
    /// 受保护媒体（ClearKey CENC）的外挂音轨地址；播放端交给 mpv 的 `--audio-file`。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub audio_url: String,
    /// 受保护媒体的临时 ClearKey（hex）。只随本次播放源返回，不落盘、不写日志。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub decryption_key: String,
}

/// 一张图片的地址与鉴权头（海报走 Authorization，不能直接塞给 <img>）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImageSource {
    pub url: String,
    #[serde(default)]
    pub headers: Vec<HttpHeader>,
    /// 图片要走这个 HTTP 代理（服务器设置）；空表示直连。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub proxy: String,
    /// P3 同步对象 ID：本机缓存未命中时由平台向核心懒加载后写入缓存再读本地文件。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub object_id: Option<String>,
}

impl Default for MediaDetail {
    fn default() -> Self {
        Self {
            id: String::new(),
            title: String::new(),
            kind: MediaKind::Unknown,
            season_number: None,
            episode_number: None,
            original_title: None,
            overview: None,
            poster_path: None,
            backdrop_path: None,
            logo_path: None,
            rating: None,
            release_date: None,
            runtime_seconds: None,
            season_count: None,
            local_season_count: None,
            episode_count: None,
            local_episode_count: None,
            status: None,
            resolution: None,
            audio_type: None,
            color_range: None,
            next_item_id: None,
            play_item_id: None,
            single_child_id: None,
            parent_id: None,
            is_favorite: None,
            is_watched: None,
            tmdb_id: None,
            imdb_id: None,
            genres: Vec::new(),
            series_id: None,
            series_name: None,
            season_name: None,
        }
    }
}

/// 条目详情：列表接口不带的信息（背景图、简介、季集数、播放入口）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaDetail {
    pub id: String,
    pub title: String,
    pub kind: MediaKind,
    /// 单集所属季号（从 1 开始）；用于 G2 内容身份。非单集为空。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub season_number: Option<i32>,
    /// 单集集号（从 1 开始）；用于 G2 内容身份。非单集为空。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub episode_number: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub original_title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub overview: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub poster_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub backdrop_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub logo_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rating: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub release_date: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub runtime_seconds: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub season_count: Option<i32>,
    /// 本地已有季数（服务器可能只刮到第一季，TMDB 却写着 10 季）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local_season_count: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub episode_count: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local_episode_count: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resolution: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub audio_type: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub color_range: Option<String>,
    /// 「继续观看」该播哪个条目（剧集里是某一集）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub play_item_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub next_item_id: Option<String>,
    /// 只有一季时，直接给出季 id，少一次请求。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub single_child_id: Option<String>,
    /// 上一级条目 id：季 → 剧集，单集 → 季。
    ///
    /// 播放记录只带得了 `parent_id`（飞牛给的是季 id），详情页靠它上溯到
    /// 整部剧，才能把多季的集合并显示；否则从「继续观看」进来只有一季。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_id: Option<String>,
    /// 详情页按钮的初始状态：是否已收藏 / 已看完。源不支持时是 None。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub is_favorite: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub is_watched: Option<bool>,
    /// 外部库 id（Emby/Jellyfin 的 ProviderIds）：Trakt 用它精确匹配，
    /// 详情页也用它做「在 TMDB / IMDb 打开」。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tmdb_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub imdb_id: Option<String>,
    /// Per-item 风格标签：服务器给了就提取（Emby/Jellyfin `Genres`、
    /// Plex `Genre`、飞牛 `genres`、本地 NFO `<genre>`），源没有数据时为空。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub genres: Vec<String>,
    /// 单集所属剧集 id / 剧名（Emby/Jellyfin 详情自带）：
    /// 播放页选集链靠它直接按季取集，少查两次季 / 剧详情。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series_name: Option<String>,
    /// 单集所属季名（Emby/Jellyfin `SeasonName`）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub season_name: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SearchMeta {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub indexed_count: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_count: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub indexing: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub degraded: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Paged<T> {
    pub items: Vec<T>,
    /// 总数；没有服务端总数的源把它设为已知下界，并用 `has_more` 显式给下一页。
    pub total: i64,
    pub page: i32,
    pub page_size: i32,
    /// 显式「还有下一页」。老源和旧配置不填（None）时沿用 total 口径；
    /// 自定义源等拿不到总数的适配器用它，避免把首批条数当成总数。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub has_more: Option<bool>,
    /// 自定义源的不透明下一页游标；普通适配器不填。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub next_cursor: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub meta: Option<SearchMeta>,
}

impl<T> Paged<T> {
    pub fn empty(page: i32, page_size: i32) -> Self {
        Self { items: Vec::new(), total: 0, page, page_size, has_more: None, next_cursor: None, meta: None }
    }

    pub fn has_more(&self) -> bool {
        match self.has_more {
            Some(value) => value,
            None => (self.page as i64) * (self.page_size as i64) < self.total,
        }
    }
}

/// 自定义源首页的一个栏目。栏目 ID 和更多入口由核心编码，客户端不解析源原始 ID。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct HomeSection {
    pub id: String,
    pub title: String,
    pub kind: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub more_id: Option<String>,
    /// 更多入口的目标类型：list 进网格，item 进详情；旧核心缺字段时客户端回退。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub more_target: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub item_count: Option<i64>,
    pub items: Vec<MediaItem>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct HomeFeed {
    pub sections: Vec<HomeSection>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct FilterOption {
    pub value: String,
    pub label: String,
}

/// 自定义源的动态筛选定义；type 保留协议字段名，dependsOn 只记录上游条件 key。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct FilterDefinition {
    pub key: String,
    pub label: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub options: Vec<FilterOption>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub depends_on: Option<String>,
}

/// 列表的筛选与排序参数。界面只传抽象值（`tv` / `movie` / `folder`），
/// 各适配器自己翻译成服务器认识的类型名。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ListQuery {
    /// 只要这些类型：`tv` / `movie` / `folder` / `episode`。空表示不按类型过滤。
    pub kinds: Vec<String>,
    /// 风格 / 类型标签，取值来自 [`Genre::id`]。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub genre: Option<String>,
    /// 排序字段：`name` / `added` / `release` / `rating` / `episode`。
    /// 空表示用服务器默认顺序。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sort: Option<String>,
    /// 是否降序。
    #[serde(default)]
    pub descending: bool,
    /// 是否穿过中间层级递归取子项。整部剧一次列出所有集时用。
    #[serde(default)]
    pub recursive: bool,
    /// 自定义源的动态筛选值；键和值都由源协议定义，普通适配器忽略。
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub filters: BTreeMap<String, Value>,
    /// 可选的不透明分页游标；只有自定义源 v2 使用，普通适配器忽略。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cursor: Option<String>,
}

/// 一个可筛选的风格。飞牛是 TMDB genre（id 是数字），Emby 直接用名字。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Genre {
    pub id: String,
    pub title: String,
}

/// 演职人员。Emby 给 `Type`（Actor/Director/Writer），飞牛给中文职位。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Person {
    /// 演员自己的 id（取头像用），没有就空。
    #[serde(default)]
    pub id: String,
    pub name: String,
    /// 演的是谁（角色名）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub role: Option<String>,
    /// 导演 / 编剧 / 演员这类职位。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub job: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub image_path: Option<String>,
}

/// 详情页「媒体信息」：一路视频 + 若干音轨。
///
/// 字段全部可空：飞牛的 `/stream` 只给一部分，Emby 给全，缺的项界面直接不显示。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaInfo {
    /// 文件 / 目录的绝对路径（详情页「位置」）。本地源只有这一项，服务器可能不给。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    /// 文件大小（字节）：飞牛取 `file_stream.size`，Emby / Jellyfin 取
    /// `MediaSources[].Size`，本地源直接 stat。详情页只对电影 / 单集显示。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub size_bytes: Option<u64>,
    /// 添加日期（unix 秒）：飞牛用 `file_stream.create_time`（毫秒），
    /// Emby / Jellyfin 用条目的 `DateCreated`，本地源用文件创建时间。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub added_at: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub video: Option<VideoInfo>,
    #[serde(default)]
    pub audios: Vec<AudioInfo>,
    /// 字幕轨。详情页和播放页的「选择字幕」都读这份，顺序和文件里的轨序一致。
    #[serde(default)]
    pub subtitles: Vec<SubtitleInfo>,
}

/// 详情页一次要的两样：轨道清单（媒体信息）+ 播放源（续播点）。
///
/// 飞牛两者读的是同一对 `/play/info` + `/stream`（核心内合并成一轮）；
/// Emby / Jellyfin 从同一份条目详情 + PlaybackInfo 响应拼出两份结果（一轮取全）。界面用一次 `mediaBundle` 拿全。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaBundle {
    /// 取不到轨道清单时为空（界面照常显示播放按钮）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub info: Option<MediaInfo>,
    /// 取不到播放源时为空（续播点当 0）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub play: Option<PlaySource>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitleInfo {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub language: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub format: Option<String>,
    #[serde(default)]
    pub is_default: bool,
    /// 图形字幕（PGS / VobSub），mpv 不能改字号。
    #[serde(default)]
    pub is_bitmap: bool,
    #[serde(default)]
    pub is_external: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VideoInfo {
    /// 一行标题，例如 `1080p SDR`。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub frame_rate: Option<f64>,
    /// 比特率，bit/s。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bit_rate: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub color_range: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub profile: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub level: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub aspect_ratio: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub interlaced: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bit_depth: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub pixel_format: Option<String>,
    #[serde(default)]
    pub dolby_vision: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AudioInfo {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub language: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub profile: Option<String>,
    /// 声道布局，例如 `stereo` / `5.1`。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub layout: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bit_rate: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub channels: Option<i32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sample_rate: Option<i32>,
    #[serde(default)]
    pub is_default: bool,
    #[serde(default)]
    pub is_external: bool,
}

/// 统一响应外壳，FFI 全部返回它。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Envelope<T> {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<T>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub code: Option<i64>,
    /// 自定义源的具名错误码（KEY_REQUIRED / CONFIRM_REQUIRED / INTERACTION_REQUIRED 等）。
    /// 与数字 `code` 分开：老端忽略未知字段，新端可按错误码分支而不解析文案。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    /// 调用方是否可以按既定预算重试；旧核心不输出该字段。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub retryable: Option<bool>,
}

impl<T> Envelope<T> {
    pub fn ok(data: T) -> Self {
        Self { ok: true, data: Some(data), error: None, code: None, error_code: None, retryable: None }
    }

    pub fn err(message: impl Into<String>, code: Option<i64>) -> Self {
        Self { ok: false, data: None, error: Some(message.into()), code, error_code: None, retryable: None }
    }

    pub fn err_with_code(message: impl Into<String>, code: Option<i64>, error_code: Option<String>) -> Self {
        Self { ok: false, data: None, error: Some(message.into()), code, error_code, retryable: None }
    }

    pub fn err_with_retryable(
        message: impl Into<String>,
        code: Option<i64>,
        error_code: Option<String>,
        retryable: bool,
    ) -> Self {
        Self {
            ok: false,
            data: None,
            error: Some(message.into()),
            code,
            error_code,
            retryable: Some(retryable),
        }
    }
}
