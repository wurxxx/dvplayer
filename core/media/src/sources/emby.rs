//! Emby 适配器。Jellyfin 与 Emby 同源（同一套 API、同一套字段），
//! 差别只在产品名与个别版本细节，因此共用这一份实现。
//!
//! 认证有两条路：
//! - 用户名 + 密码：`POST /Users/AuthenticateByName` 换 `AccessToken`；
//! - API Key：把用户名留空、密码填 Key（界面上以后可以单独放一个「API Key」框）。
//!
//! 所有请求都带 `X-Emby-Token`。播放走 `Static=true` 直连原文件，不转码——
//! 解码交给 mpv，服务端只当文件服务器（和飞牛一致）。

use std::collections::{HashMap, HashSet};
use std::sync::Mutex;
use std::time::Duration;

use reqwest::blocking::Client;
use reqwest::Method;
use serde::de::DeserializeOwned;
use serde::Deserialize;

use crate::error::{percent_encode, MediaError, Result};
use crate::models::{
    Person,
    AudioInfo, MediaInfo, SubtitleInfo, VideoInfo,
    AudioTrack, Genre, HttpHeader, ImageSource, ItemSource, ListQuery, MediaDetail, MediaItem,
    MediaKind, MediaLibrary, Paged, PlayRecord, PlaySource, SubtitleTrack,
};
use crate::sources::{
    client_device, client_version, iso8601_to_unix, job_label, language_label,
    login_error_context, login_parse_failure_note, redirect_note, response_content_type,
    subtitle_extension, MediaSource,
};
use crate::sources::{auth, routing};

const TICKS_PER_SECOND: i64 = 10_000_000;

/// 列表接口要的字段：不带 MediaStreams（单集几十条，翻页会很重）。
/// `UserDataLastPlayedDate` 必须显式要：Emby ≥ 4.8.1 起只有 Fields 里
/// 点了名的 UserData 子字段才返回，没带它 records() 的「最后播放」恒为
/// 空，源卡片只能停在旧快照上。
const LIST_FIELDS: &str = "Overview,ProductionYear,RunTimeTicks,UserData,UserDataLastPlayedDate,\
ImageTags,\
BackdropImageTags,ParentId,SeriesId,SeriesName,IndexNumber,ParentIndexNumber,\
ChildCount,RecursiveItemCount,CommunityRating,Status,PremiereDate,ProviderIds";

/// 「不是季」条目 id 缓存的容量上限：只用于省掉重复探测，到上限整体清空。
const NOT_A_SEASON_CACHE_MAX: usize = 256;

/// 详情 / 播放要的字段：多出原名、轨道、文件路径。
/// `UserDataLastPlayedDate` 的显式要求同 [LIST_FIELDS]。
const DETAIL_FIELDS: &str = "Overview,ProductionYear,RunTimeTicks,UserData,UserDataLastPlayedDate,\
ImageTags,\
BackdropImageTags,ParentId,SeriesId,SeriesName,SeasonName,IndexNumber,ParentIndexNumber,\
ChildCount,RecursiveItemCount,CommunityRating,OfficialRating,Status,PremiereDate,\
OriginalTitle,MediaStreams,MediaSources,Path,Container,PrimaryImageAspectRatio,People,\
ProviderIds,Genres";

pub struct EmbySource {
    pub id: String,
    pub name: String,
    /// 界面上显示的产品名（`Emby` / `Jellyfin`）：两者共用这份实现，
    /// 报错和提示里不能互相叫错名字。
    label: String,
    pub base: String,
    username: String,
    password: String,
    /// 凭据（token）与重登收敛状态机：鉴权类 401 后重登一次并重试，
    /// 见 [`crate::sources::auth`]。
    auth: auth::Auth,
    user_id: Option<String>,
    http: Client,
    /// 用户设的 HTTP 代理；空表示直连。
    proxy: String,
    /// 当前播放会话。Emby 的进度上报要 `MediaSourceId` + `PlaySessionId`，
    /// 每 10 秒一次不能都去查 PlaybackInfo，播放开始时记下来。
    play: Mutex<Option<PlaySession>>,
    /// 季 id → 所属剧集 id。列剧集的子项时从季条目顺手填（零额外请求）；
    /// 没命中时用轻量查询探测一次。`children` 靠它把「取季下的集」切到
    /// 专用接口 `GET /Shows/{series}/Episodes?SeasonId=`。
    season_series: Mutex<HashMap<String, String>>,
    /// 已确认「不是季」的条目 id：不再探测。只是省请求的优化，
    /// 到容量上限就整体清空重新积累。
    not_a_season: Mutex<HashSet<String>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ListMode {
    /// 媒体库 / 分类页：递归平铺已刮削资源。
    Library,
    /// 条目详情：只取直接子项，保留 Series → Season → Episode。
    Children,
}

/// 一次播放会话：`Sessions/Playing` 系列接口的身份。
struct PlaySession {
    item_id: String,
    media_source_id: String,
    id: String,
    /// 已经发过 `Sessions/Playing`（服务端要求先注册会话再报进度）。
    started: bool,
}

impl EmbySource {
    pub fn new(
        id: String,
        name: String,
        label: String,
        base: String,
        username: String,
        password: String,
        proxy: String,
    ) -> Self {
        Self {
            id,
            name,
            label,
            base: base.trim_end_matches('/').to_string(),
            username,
            password,
            auth: auth::Auth::new(),
            user_id: None,
            http: super::authenticated_http_client(&proxy),
            proxy,
            play: Mutex::new(None),
            season_series: Mutex::new(HashMap::new()),
            not_a_season: Mutex::new(HashSet::new()),
        }
    }

    pub fn login(&mut self) -> Result<()> {
        // 登录流程里的请求（查用户、取服务器名）遇到 401 不再触发重登自愈，
        // 避免「登录 → 401 → 又登录」的递归。
        let _guard = auth::LoginGuard::enter();

        if self.username.trim().is_empty() {
            // API Key 模式：把 Key 当 token 用，再查一次当前用户拿 UserId。
            let key = self.password.trim().to_string();
            if key.is_empty() {
                return Err(MediaError::Other(format!(
                    "{}：用户名或 API Key 至少填一个",
                    self.label
                )));
            }
            self.auth.set(key);
            self.user_id = Some(self.current_user_id()?);
            self.adopt_public_name();
            return Ok(());
        }

        let (token, user) = self.authenticate()?;
        self.auth.set(token);
        self.user_id = match user {
            Some(id) if !id.is_empty() => Some(id),
            _ => Some(self.current_user_id()?),
        };
        self.adopt_public_name();

        Ok(())
    }

    /// 用户名 + 密码换 `AccessToken`：`POST /Users/AuthenticateByName`。
    ///
    /// 初次登录与 401 后的重登共用。请求只带客户端信息、不带旧 token
    /// （登录接口语义如此；重登时旧 token 已作废，带着也没有意义）。
    /// 返回 `(AccessToken, 登录响应里的用户 id)`；用户 id 可能缺失，
    /// 由调用方决定是否补查。
    fn authenticate(&self) -> Result<(String, Option<String>)> {
        #[derive(Deserialize)]
        #[serde(rename_all = "PascalCase")]
        struct LoginDto {
            #[serde(default)]
            access_token: String,
            #[serde(default)]
            user: Option<UserDto>,
        }

        let body = serde_json::json!({
            "Username": self.username,
            "Pw": self.password,
        });

        let url = self.url("/Users/AuthenticateByName", &[]);
        let client = self.client_header_anonymous();
        let response = self
            .http
            .post(url.clone())
            .header("X-Emby-Authorization", client.clone())
            .header("Authorization", client)
            .header("Content-Type", "application/json")
            .body(body.to_string())
            .send()
            .map_err(super::http_error)?;

        // 401 时把请求地址、状态码和最终地址一起写进错误：反代把 http 301 到
        // https 时，POST 会被改写成 GET，服务端回的就是「账号不对」。
        let status = response.status();
        let final_url = response.url().as_str().to_string();
        // Content-Type 要在 read_body 消费响应之前取，解析失败的报错用它说明响应形态。
        let content_type = response_content_type(&response);

        let text = match self.read_body(response) {
            Ok(text) => text,
            Err(err) => {
                return Err(login_error_context(
                    &self.label,
                    &url,
                    &final_url,
                    status.as_u16(),
                    err,
                ))
            }
        };

        let parsed: LoginDto = serde_json::from_str(&text).map_err(|e| {
            // 关键诊断（Content-Type、体长度、网页提示）排在体摘录之前：
            // FFI 出口限长 200 字符，排最后的摘录先被截断，诊断信息才不会被吃掉。
            let mut msg = format!(
                "{} 登录返回无法解析（HTTP {}）：{e}｜{}{}",
                self.label,
                status.as_u16(),
                login_parse_failure_note(content_type.as_deref(), &text),
                redirect_note(&url, &final_url),
            );
            if !text.is_empty() {
                msg.push_str(&format!("｜{}", truncate(&text, 160)));
            }
            MediaError::Api { code: 0, msg }
        })?;

        if parsed.access_token.is_empty() {
            return Err(MediaError::Other(format!(
                "{} 登录失败：没有拿到 AccessToken",
                self.label
            )));
        }

        let user = parsed.user.and_then(|user| (!user.id.is_empty()).then_some(user.id));
        Ok((parsed.access_token, user))
    }

    /// 401 自愈用的重登：换回新 token（见 [`crate::sources::auth`]）。
    ///
    /// 账号不变，用户 id 沿用现有的；API Key 模式则重新校验 Key
    /// （Key 被吊销时这一步会 401，错误原样上抛）。不做「采纳服务器名」
    /// 之类的副作用：名字在初次登录时已经定下。
    fn relogin(&self) -> Result<String> {
        if self.username.trim().is_empty() {
            let key = self.password.trim();
            if key.is_empty() {
                return Err(MediaError::Other(format!(
                    "{}：用户名或 API Key 至少填一个",
                    self.label
                )));
            }
            self.current_user_id()?;
            return Ok(key.to_string());
        }

        let (token, _user) = self.authenticate()?;
        Ok(token)
    }

    /// Emby / Jellyfin 的 `/System/Info/Public` 不需要登录就能读到服务器名。
    /// 用户没填名称（或只留了类型名）时用它，别把「Emby」当成服务器名。
    fn adopt_public_name(&mut self) {
        if !self.has_placeholder_name() {
            return;
        }

        #[derive(Deserialize)]
        #[serde(rename_all = "PascalCase")]
        struct PublicInfo {
            #[serde(default)]
            server_name: String,
        }

        let Ok(info) = self.get::<PublicInfo>("/System/Info/Public", &[]) else {
            return;
        };
        let name = info.server_name.trim();
        if !name.is_empty() {
            self.name = name.to_string();
        }
    }

    /// 名字是空的、或者只是产品名（`Emby` / `Jellyfin`）或表单占位符时，
    /// 说明用户没真的选过名字，可以用服务器自己的名字覆盖。
    fn has_placeholder_name(&self) -> bool {
        // 口径集中在 sources::is_placeholder_name，各端判断必须与它一致。
        super::is_placeholder_name(&self.name, &self.label)
    }

    /// 当前用户 id：API Key 模式与登录后补查都走这里。
    fn current_user_id(&self) -> Result<String> {
        let user: UserDto = self.get("/Users/Me", &[])?;
        if user.id.is_empty() {
            return Err(MediaError::Other(format!("{}：拿不到用户 id", self.label)));
        }
        Ok(user.id)
    }

    fn user_id(&self) -> Result<&str> {
        self.user_id
            .as_deref()
            .ok_or_else(|| MediaError::Other(format!("{} 未登录", self.label)))
    }

    pub fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        #[derive(Deserialize)]
        #[serde(rename_all = "PascalCase")]
        struct ViewsDto {
            // 与 jellyfin 同型容错：会发显式 null 的服务器在账号无库时
            // Items 给 null，严格解析失败会让整条库列表静默空白。
            #[serde(default, deserialize_with = "null_as_default")]
            items: Vec<ItemDto>,
        }

        let user = self.user_id()?;
        // `/Views` 默认不带 `ImageTags`：合集库（BoxSet）的封面就在 Primary 上，
        // 不显式要图的话库卡片只剩一块渐变占位。
        let query = vec![
            ("Fields", "ImageTags,PrimaryImageAspectRatio".to_string()),
            ("EnableImages", "true".to_string()),
            ("ImageTypeLimit", "1".to_string()),
            ("EnableImageTypes", "Primary".to_string()),
        ];
        let views: ViewsDto = self.get(&format!("/Users/{user}/Views"), &query)?;

        Ok(views
            .items
            .into_iter()
            .map(|v| MediaLibrary {
                poster_path: has_image(&v, "Primary").then(|| format!("{}/Primary", v.id)),
                item_count: None,
                category: v.collection_type.unwrap_or_default(),
                id: v.id,
                title: v.name,
                source_id: self.id.clone(),
            })
            .collect())
    }

    /// 库 / 分类视图：递归取出目录里已刮削的电影、剧集和独立视频。
    pub fn items(
        &self,
        library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        self.list(library_id, page, page_size, query, ListMode::Library)
    }

    /// 条目子项：剧集 → 季 → 集必须保持直接子级，不能递归成一大堆单集。
    ///
    /// 「取季下的集」优先走专用接口 `GET /Shows/{series}/Episodes?SeasonId=`
    /// （一次返回整季；通用 `/Users/{uid}/Items` 只能逐页翻）。季 → 剧集的
    /// 映射来自缓存（列剧集子项时顺手填），没命中时轻量探测一次；老服务器
    /// 没有该端点或返回异常时回退通用路径。
    pub fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        let parent_id = routing::base(parent_id);
        // 专用接口一次返回全量，只在第一页尝试；后面的页仍走通用分页。
        if page <= 1 {
            if let Some(series_id) = self.season_series_id(parent_id) {
                match self.shows_episodes(&series_id, parent_id, page, page_size) {
                    Ok(paged) => return Ok(paged),
                    Err(_) => {
                        // 专用接口失败：丢掉映射，这一次和以后都走通用路径。
                        // 瞬时故障（反代 5xx）下次列剧集子项时会重新填回缓存。
                        self.season_series
                            .lock()
                            .unwrap_or_else(|poisoned| poisoned.into_inner())
                            .remove(parent_id);
                    }
                }
            }
        }
        self.list(parent_id, page, page_size, query, ListMode::Children)
    }

    /// 季所属的剧集 id。先查缓存（列剧集的子项时已顺手填好，零额外请求）；
    /// 没命中就用只问 Type / SeriesId / ParentId 的轻量查询探测一次，探测
    /// 结果进缓存。确认不是季的 id 记下不再探测；探测失败（传输错误）不缓存。
    fn season_series_id(&self, parent_id: &str) -> Option<String> {
        {
            let cache = self
                .season_series
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(series_id) = cache.get(parent_id) {
                return Some(series_id.clone());
            }
        }
        if self.is_known_not_season(parent_id) {
            return None;
        }

        let user = self.user_id().ok()?;
        let query = vec![("Fields", "Type,SeriesId,ParentId".to_string())];
        let item: ItemDto = match self.get(&format!("/Users/{user}/Items/{parent_id}"), &query)
        {
            Ok(item) => item,
            Err(err) => {
                // 「不存在 / 无权限」是确定的，记下不再探测；传输错误可能是
                // 瞬时的，下次再试。
                if matches!(err, MediaError::Api { .. }) {
                    self.mark_not_a_season(parent_id);
                }
                return None;
            }
        };
        if item.item_type != "Season" {
            self.mark_not_a_season(parent_id);
            return None;
        }
        let series_id = item
            .series_id
            .or(item.parent_id)
            .filter(|s| !s.is_empty())?;
        self.season_series
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .insert(parent_id.to_string(), series_id.clone());
        Some(series_id)
    }

    /// 季集专用接口：`GET /Shows/{series_id}/Episodes?SeasonId={season_id}`，
    /// 一次返回该季全部集（官方 TvShowsService `getShowsByIdEpisodes`）。
    ///
    /// `Fields` 与通用列表路径对齐（LIST_FIELDS 含 UserData），并要图片；
    /// 社区反馈 4.9.x 起非管理员账号该接口返回的 MediaSources 可能不完整，
    /// 但那只影响详情 / 播放路径——本列表不用 MediaSources，详情路径仍走
    /// 原来的 `/Users/{uid}/Items/{id}`。返回空列表或被截断
    /// （TotalRecordCount 大于实收条数）视为异常，由调用方回退通用路径。
    fn shows_episodes(
        &self,
        series_id: &str,
        season_id: &str,
        page: i32,
        page_size: i32,
    ) -> Result<Paged<MediaItem>> {
        let query = vec![
            ("SeasonId", season_id.to_string()),
            ("Fields", LIST_FIELDS.to_string()),
            ("EnableUserData", "true".to_string()),
            ("EnableImages", "true".to_string()),
            ("ImageTypeLimit", "1".to_string()),
            ("EnableImageTypes", "Primary,Backdrop".to_string()),
        ];
        let dto: ItemQueryDto = self.get(&format!("/Shows/{series_id}/Episodes"), &query)?;

        if dto.items.is_empty() {
            return Err(MediaError::Other("季集专用接口没有返回集".into()));
        }
        if dto.total_record_count > dto.items.len() as i64 {
            return Err(MediaError::Other("季集专用接口返回被截断".into()));
        }

        Ok(Paged {
            total: if dto.total_record_count > 0 {
                dto.total_record_count
            } else {
                dto.items.len() as i64
            },
            items: dto.items.iter().map(|d| self.map_item(d)).collect(),
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    /// 记下季条目 → 所属剧集 id（列表结果里顺手填，零额外请求）。
    fn remember_seasons(&self, items: &[ItemDto]) {
        let mut cache = self
            .season_series
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        for item in items {
            if item.item_type != "Season" {
                continue;
            }
            let Some(series_id) = item
                .series_id
                .as_deref()
                .or(item.parent_id.as_deref())
                .filter(|s| !s.is_empty())
            else {
                continue;
            };
            cache.insert(item.id.clone(), series_id.to_string());
        }
    }

    fn is_known_not_season(&self, id: &str) -> bool {
        self.not_a_season
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .contains(id)
    }

    fn mark_not_a_season(&self, id: &str) {
        let mut set = self
            .not_a_season
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if set.len() >= NOT_A_SEASON_CACHE_MAX {
            set.clear();
        }
        set.insert(id.to_string());
    }

    /// Emby 的风格就是 `Genres` 名字，库内 `ParentId` 限定范围。
    pub fn genres(&self, scope_id: &str) -> Result<Vec<Genre>> {
        let query = vec![
            ("ParentId", scope_id.to_string()),
            ("Recursive", "true".into()),
            ("Fields", "ItemType".into()),
        ];

        let dto: ItemQueryDto = self.get("/Genres", &query)?;
        Ok(dto
            .items
            .iter()
            .filter(|d| !d.name.is_empty())
            .map(|d| Genre {
                id: d.name.clone(),
                title: d.name.clone(),
            })
            .collect())
    }

    /// Emby / Jellyfin 的搜索：`/Users/{uid}/Items?searchTerm=`，跨库递归。
    pub fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }

        let user = self.user_id()?;
        let params = vec![
            ("SearchTerm", q.to_string()),
            ("Recursive", "true".into()),
            ("Limit", "60".into()),
            ("IncludeItemTypes", "Movie,Series,Episode".into()),
            ("Fields", LIST_FIELDS.into()),
            ("EnableImages", "true".into()),
            ("ImageTypeLimit", "1".into()),
            ("EnableImageTypes", "Primary,Backdrop".into()),
        ];

        let dto: ItemQueryDto = self.get(&format!("/Users/{user}/Items"), &params)?;
        Ok(dto.items.iter().map(|d| self.map_item(d)).collect())
    }

    fn list(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        opts: &ListQuery,
        mode: ListMode,
    ) -> Result<Paged<MediaItem>> {
        let user = self.user_id()?;
        let query = Self::list_query(parent_id, page, page_size, opts, mode);
        let dto: ItemQueryDto = self.get(&format!("/Users/{user}/Items"), &query)?;

        // 季 → 剧集的映射顺手记下来：下次取这一季的集直接走专用接口。
        self.remember_seasons(&dto.items);

        Ok(Paged {
            total: dto.total_record_count,
            items: dto.items.iter().map(|d| self.map_item(d)).collect(),
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    fn list_query(
        parent_id: &str,
        page: i32,
        page_size: i32,
        opts: &ListQuery,
        mode: ListMode,
    ) -> Vec<(&'static str, String)> {
        // 用 i64 算偏移：page/size 都是 i32，极端值相乘会溢出成负数。
        let start = (i64::from(page.max(1) - 1) * i64::from(page_size.max(1))).to_string();
        let limit = page_size.to_string();

        let mut include_types: Vec<&str> = Vec::new();
        for kind in &opts.kinds {
            let types = match kind.as_str() {
                "tv" | "series" => vec!["Series"],
                "movie" => vec!["Movie"],
                "episode" => vec!["Episode"],
                "folder" => vec!["Folder", "BoxSet", "CollectionFolder"],
                _ => Vec::new(),
            };
            for item_type in types {
                if !include_types.contains(&item_type) {
                    include_types.push(item_type);
                }
            }
        }

        // 库 / 分类页要穿过中间目录，直接取已经刮削好的媒体条目；文件夹分类
        // 仍只列直接目录。children() 用于剧集层级，始终保持直接子级。
        let folder_only = !opts.kinds.is_empty() && opts.kinds.iter().all(|kind| kind == "folder");
        // 详情页跨季列集显式要求递归；媒体库/分类页仍按原规则平铺。
        let recursive = opts.recursive || (mode == ListMode::Library && !folder_only);
        if include_types.is_empty() && recursive {
            include_types.extend(["Movie", "Series", "Video", "MusicVideo", "Trailer"]);
        }

        let sort_by = match opts.sort.as_deref() {
            Some("name") => "SortName",
            Some("added") => "DateCreated",
            Some("release") => "PremiereDate",
            Some("rating") => "CommunityRating",
            // 整部剧的集按季、集号排，跨季连续列表靠它。
            // 追加 DateCreated 作次级唯一键：同一集有多个版本（1080p/4K）时前两个键
            // 完全相同，Emby 对相同排序键的跨页顺序无保证，分页会重复/遗漏；
            // DateCreated 不可变且基本唯一，分页因此稳定（UI 层的分批合并去重是兜底）。
            Some("episode") => "ParentIndexNumber,IndexNumber,DateCreated",
            _ => "SortName",
        };

        let mut query = vec![
            ("ParentId", parent_id.to_string()),
            ("Recursive", recursive.to_string()),
            ("StartIndex", start),
            ("Limit", limit),
            ("SortBy", sort_by.to_string()),
            (
                "SortOrder",
                if opts.descending {
                    "Descending"
                } else {
                    "Ascending"
                }
                .into(),
            ),
            ("Fields", LIST_FIELDS.into()),
            // 递归列集时 Emby 默认可能不带观看进度；续播高亮要靠它。
            ("EnableUserData", "true".into()),
            ("EnableImages", "true".into()),
            ("ImageTypeLimit", "1".into()),
            ("EnableImageTypes", "Primary,Backdrop".into()),
        ];

        if !include_types.is_empty() {
            query.push(("IncludeItemTypes", include_types.join(",")));
        }
        if recursive {
            // 平铺媒体条目时不要把成员藏在 BoxSet 后；旧版本用前一个参数名。
            query.push(("GroupItemsIntoCollections", "false".into()));
            query.push(("CollapseBoxSetItems", "false".into()));
        }
        if let Some(genre) = opts.genre.as_deref().filter(|g| !g.is_empty()) {
            query.push(("Genres", genre.to_string()));
        }

        query
    }

    pub fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        let base = routing::base(item_id);
        let d = self.item(base)?;
        // 详情已经拿到季条目的 SeriesId：顺手填季→剧缓存，接下来取这一季的集
        // 直接走专用接口，省掉 season_series_id 的一次探测请求。
        self.remember_seasons(std::slice::from_ref(&d));
        // 单集详情同样带季（ParentId）和 SeriesId：播放页直接按季取集时
        // 缓存已命中，不必再探测季条目。
        if d.item_type == "Episode" {
            if let (Some(season_id), Some(series_id)) = (
                d.parent_id.as_deref().filter(|s| !s.is_empty()),
                d.series_id.as_deref().filter(|s| !s.is_empty()),
            ) {
                self.season_series
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .insert(season_id.to_string(), series_id.to_string());
            }
        }
        let item = self.map_item(&d);
        let playable = matches!(
            item.kind,
            MediaKind::Movie | MediaKind::Episode | MediaKind::Video
        );

        Ok(MediaDetail {
            id: item_id.to_owned(),
            title: item.title.clone(),
            kind: item.kind,
            season_number: d.parent_index_number.filter(|v| *v > 0),
            episode_number: d.index_number.filter(|v| *v > 0),
            original_title: d.original_title.clone(),
            overview: item.overview.clone(),
            poster_path: item.poster_path.clone(),
            backdrop_path: item.backdrop_path.clone(),
            logo_path: has_image(&d, "Logo").then(|| format!("{base}/Logo")),
            rating: item.rating,
            release_date: item.release_date.clone(),
            runtime_seconds: item.runtime_seconds,
            season_count: item.season_count,
            local_season_count: item.season_count,
            episode_count: item.episode_count,
            local_episode_count: item.local_episode_count,
            status: item.status.clone(),
            resolution: item.resolution.clone(),
            audio_type: None,
            color_range: None,
            next_item_id: None,
            play_item_id: playable.then(|| item_id.to_owned()),
            single_child_id: item.single_child_id,
            parent_id: item.parent_id.clone(),
            is_favorite: d.user_data.as_ref().map(|u| u.is_favorite),
            is_watched: d.user_data.as_ref().map(|u| u.played),
            tmdb_id: d
                .provider_ids
                .as_ref()
                .and_then(|p| p.tmdb.clone())
                .filter(|s| !s.is_empty()),
            imdb_id: d
                .provider_ids
                .as_ref()
                .and_then(|p| p.imdb.clone())
                .filter(|s| !s.is_empty()),
            genres: d.genres.clone(),
            series_id: d.series_id.clone().filter(|s| !s.is_empty()),
            series_name: d.series_name.clone().filter(|s| !s.is_empty()),
            season_name: d.season_name.clone().filter(|s| !s.is_empty()),
        })
    }

    pub fn records(&self) -> Result<Vec<PlayRecord>> {
        let user = self.user_id()?;

        // `/Items/Resume` 就是服务器维护的「继续观看」，按最近播放倒序。
        let query = vec![
            ("MediaTypes", "Video".into()),
            ("Limit", "30".into()),
            ("Fields", LIST_FIELDS.into()),
            ("EnableImages", "true".into()),
            ("ImageTypeLimit", "2".into()),
            // 继续观看卡在桌面和手机上都用横版剧照铺满，所以两种图都要。
            ("EnableImageTypes", "Primary,Backdrop".into()),
        ];

        let dto: ItemQueryDto = self.get(&format!("/Users/{user}/Items/Resume"), &query)?;

        Ok(dto
            .items
            .iter()
            .filter_map(|d| {
                let item = self.map_item(d);
                let duration = item.runtime_seconds.unwrap_or(0);
                if duration == 0 {
                    return None;
                }

                let position = d
                    .user_data
                    .as_ref()
                    .map(|u| u.playback_position_ticks.max(0) as u64 / TICKS_PER_SECOND as u64)
                    .unwrap_or(0);

                Some(PlayRecord {
                    item_id: item.id,
                    title: item.title,
                    source_id: self.id.clone(),
                    series_title: d.series_name.clone().filter(|s| !s.is_empty()),
                    parent_id: d.parent_id.clone().filter(|s| !s.is_empty()),
                    series_id: d.series_id.clone().filter(|s| !s.is_empty()),
                    season_number: d.parent_index_number.filter(|v| *v > 0),
                    episode_number: d.index_number.filter(|v| *v > 0),
                    poster_path: item.poster_path,
                    // 这一条自己的横版剧照（Emby 的单集会带 BackdropImageTags）。
                    // 没给就是 None，界面退回海报，不去猜剧集的图。
                    backdrop_path: item.backdrop_path.clone(),
                    position_seconds: position.min(duration),
                    duration_seconds: duration,
                    last_played: d
                        .user_data
                        .as_ref()
                        .and_then(|u| u.last_played_date.as_deref())
                        .and_then(iso8601_to_unix),
                })
            })
            .collect())
    }

    /// 回写进度：走 `Sessions/Playing/Progress`，和 Emby 自己客户端一致。
    ///
    /// 有些服务端的反代没放行 `/Users/{id}/Items/{id}/UserData`（Monta HD 的
    /// Emby 4.9 就直接 404），所以失败时退回老写法。
    pub fn report_progress(&self, item_id: &str, position: i64, _duration: i64) -> Result<()> {
        let item_id = routing::base(item_id);
        self.report_session(item_id, position, false)
            .or_else(|_| self.write_user_data(item_id, position))
    }

    /// 播放结束 / 关窗：`Stopped` 之后服务端才把位置写进 UserData。
    pub fn report_stopped(&self, item_id: &str, position: i64, _duration: i64) -> Result<()> {
        let item_id = routing::base(item_id);
        self.report_session(item_id, position, true)
            .or_else(|_| self.write_user_data(item_id, position))
    }

    /// 老写法：直接改用户数据。适合没开 Sessions 路由的服务端。
    fn write_user_data(&self, item_id: &str, position: i64) -> Result<()> {
        let item_id = routing::base(item_id);
        let user = self.user_id()?;
        let body = serde_json::json!({
            "PlaybackPositionTicks": position.max(0) * TICKS_PER_SECOND,
        });

        self.post_empty(&format!("/Users/{user}/Items/{item_id}/UserData"), &body)
    }

    /// `Sessions/Playing` 系列要的播放会话；没播过就先查一次 PlaybackInfo。
    fn session_for(&self, item_id: &str) -> Result<(String, String)> {
        let item_id = routing::base(item_id);
        if let Ok(slot) = self.play.lock() {
            if let Some(play) = slot.as_ref() {
                if play.item_id == item_id {
                    return Ok((play.media_source_id.clone(), play.id.clone()));
                }
            }
        }

        let user = self.user_id()?;
        let info: PlaybackInfoDto = self
            .post_json(
                &format!("/Items/{item_id}/PlaybackInfo"),
                &serde_json::json!({ "UserId": user }),
            )
            .unwrap_or_default();
        let media_id = info
            .media_sources
            .first()
            .map(|m| m.id.clone())
            .unwrap_or_default();
        let id = new_session_id();

        if let Ok(mut slot) = self.play.lock() {
            *slot = Some(PlaySession {
                item_id: item_id.to_string(),
                media_source_id: media_id.clone(),
                id: id.clone(),
                started: false,
            });
        }

        Ok((media_id, id))
    }

    fn report_session(&self, item_id: &str, position: i64, stopped: bool) -> Result<()> {
        let item_id = routing::base(item_id);
        let (media_id, session_id) = self.session_for(item_id)?;
        let body = serde_json::json!({
            "ItemId": item_id,
            "MediaSourceId": media_id,
            "PlaySessionId": session_id,
            "PositionTicks": position.max(0) * TICKS_PER_SECOND,
            "IsPaused": false,
            "IsMuted": false,
            "PlayMethod": "DirectStream",
            "RepeatMode": "RepeatNone",
            "VolumeLevel": 100,
            "CanSeek": true,
            "PlaylistIndex": 0,
            "PlaylistLength": 0,
        });

        if stopped {
            let result = self.post_empty("/Sessions/Playing/Stopped", &body);
            if let Ok(mut slot) = self.play.lock() {
                *slot = None;
            }
            return result;
        }

        // 第一次先注册会话，服务端才会认后面的 Progress。
        let first = match self.play.lock() {
            Ok(mut slot) => match slot.as_mut() {
                Some(play) if play.item_id == item_id && !play.started => {
                    play.started = true;
                    true
                }
                _ => false,
            },
            Err(_) => false,
        };
        if first {
            // 先注册会话，服务端才认后面的 Progress；注册失败就别假装成功了。
            self.post_empty("/Sessions/Playing", &body)?;
        }

        self.post_empty("/Sessions/Playing/Progress", &body)
    }

    /// 同一条目的多个可选版本（Emby 的 `MediaSources`）。
    ///
    /// 版本 id 带一个不透明选择器 `~media=<MediaSourceId>`；裸 id 仍表示
    /// 「服务器默认版本」，老界面不受影响。只有一个版本时返回空表，
    /// 上层继续用原始条目 id。
    pub fn versions(&self, item_id: &str) -> Result<Vec<ItemSource>> {
        let base = routing::base(item_id);
        let user = self.user_id()?;
        let info: PlaybackInfoDto = self.post_json(
            &format!("/Items/{base}/PlaybackInfo"),
            &serde_json::json!({ "UserId": user }),
        )?;
        if info.media_sources.len() < 2 {
            return Ok(Vec::new());
        }
        let progress = self
            .item(base)
            .map(|d| self.map_item(&d).progress)
            .unwrap_or(0.0);
        Ok(info
            .media_sources
            .into_iter()
            .filter(|media| !media.id.is_empty())
            .map(|media| ItemSource {
                item_id: routing::route(base, &[("media", media.id.as_str())]),
                source_id: self.id.clone(),
                source_name: self.name.clone(),
                resolution: source_resolution(&media),
                progress,
                available: true,
                label: version_label(&media),
            })
            .collect())
    }

    pub fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        let (base, selector) = routing::split(item_id);
        let (item, playback) = self.fetch_detail_raw(base)?;
        let info = playback.map_err(|err| {
            // 以前 `unwrap_or_default()` 把错误吞掉，返回一个没有 MediaSourceId、
            // 没有轨道、时长 0 的「成功」，播放器只能黑屏。
            MediaError::Other(format!("读取播放信息失败：{err}"))
        })?;
        Ok(self.build_play_source(base, selector, &item, &info))
    }

    /// 用已经取到的条目详情 + PlaybackInfo 拼播放源；`media_bundle` 复用同一份响应。
    fn build_play_source(
        &self,
        item_id: &str,
        selector: Option<&str>,
        item: &ItemDto,
        info: &PlaybackInfoDto,
    ) -> PlaySource {
        let wanted = routing::field(selector, "media");
        let media = wanted
            .as_deref()
            .and_then(|id| info.media_sources.iter().find(|m| m.id == id).cloned())
            .or_else(|| info.media_sources.first().cloned())
            .unwrap_or_default();
        let media_id = media.id.clone();

        // 进度上报要用这个会话；换集时旧的自动作废。
        if let Ok(mut slot) = self.play.lock() {
            *slot = Some(PlaySession {
                item_id: item_id.to_string(),
                media_source_id: media_id.clone(),
                id: new_session_id(),
                started: false,
            });
        }

        // 静态直连：原文件不转码，容器与轨道都由 mpv 自己解。
        // token 走 `X-Emby-Token` 请求头（见 PlaySource.headers），
        // 不拼进 URL：URL 会进日志 / 错误文本，等于把 token 写进文件。
        let mut url = format!("{}/Videos/{item_id}/stream?Static=true", self.base);
        if !media_id.is_empty() {
            url.push_str(&format!("&MediaSourceId={}", percent_encode(&media_id)));
        }

        let streams = if media.media_streams.is_empty() {
            item.media_streams.clone().unwrap_or_default()
        } else {
            media.media_streams.clone()
        };

        let video = streams.iter().find(|s| s.kind == "Video").cloned();
        let resolution = video.as_ref().and_then(resolution_label);
        let color_range = video.as_ref().and_then(color_label);
        let dolby_vision = video.as_ref().is_some_and(is_dolby_vision);
        // 流里带 profile 数字时带出去：播放端起播前就能定 P5 软解 / P7·P8 的
        // SDR 呈现。只有 video_range_type 是 DOVI* 家族、数字缺失时留 None，
        // 由播放端起播后的补判兜住。
        let dv_profile = video.as_ref().and_then(|v| v.dv_profile_number());

        let audio_streams: Vec<AudioTrack> = streams
            .iter()
            .filter(|s| s.kind == "Audio")
            .map(|s| AudioTrack {
                guid: s.index.to_string(),
                language: s.language.clone().filter(|v| !v.is_empty()),
                codec: s.codec.clone().filter(|v| !v.is_empty()),
                profile: s.profile.clone().filter(|v| !v.is_empty()),
                channels: s.channels.unwrap_or(0),
                is_default: s.is_default,
            })
            .collect();

        // 外挂字幕要给播放器一个能直接下载的地址（带服务器自己的路径），
        // 内嵌字幕在视频流里，不需要单独下载。
        let subtitle_streams: Vec<SubtitleTrack> = streams
            .iter()
            .filter(|s| s.kind == "Subtitle")
            .map(|s| {
                let is_bitmap = !s.is_text_subtitle_stream.unwrap_or(s.is_external);
                let url = s.is_external.then(|| {
                    let source = if media_id.is_empty() {
                        "-"
                    } else {
                        media_id.as_str()
                    };
                    format!(
                        "{}/Videos/{item_id}/{}/Subtitles/{}/Stream.{}",
                        self.base,
                        percent_encode(source),
                        s.index,
                        subtitle_extension(s.codec.as_deref().unwrap_or_default(), is_bitmap)
                    )
                });
                SubtitleTrack {
                    guid: s.index.to_string(),
                    language: s.language.clone().filter(|v| !v.is_empty()),
                    codec: s.codec.clone().filter(|v| !v.is_empty()),
                    format: s.codec.clone().filter(|v| !v.is_empty()),
                    is_external: s.is_external,
                    is_bitmap,
                    url,
                }
            })
            .collect();

        let position = item
            .user_data
            .as_ref()
            .map(|u| (u.playback_position_ticks.max(0) / TICKS_PER_SECOND) as u64)
            .unwrap_or(0);

        let duration = media
            .run_time_ticks
            .or(item.run_time_ticks)
            .map(|t| (t.max(0) / TICKS_PER_SECOND) as u64)
            .unwrap_or(0);

        PlaySource {
            item_id: item_id.to_string(),
            title: item.name.clone(),
            url,
            headers: self.auth_headers(),
            is_direct: true,
            disc: false,
            media_guid: if media_id.is_empty() {
                item_id.to_string()
            } else {
                media_id
            },
            video_guid: video.as_ref().map(|v| v.index.to_string()),
            audio_guid: audio_streams
                .iter()
                .find(|a| a.is_default)
                .map(|a| a.guid.clone()),
            subtitle_guid: None,
            position_seconds: position,
            duration_seconds: duration,
            overview: item.overview.clone(),
            poster_path: has_image(&item, "Primary").then(|| format!("{item_id}/Primary")),
            resolution,
            color_range,
            dolby_vision,
            dv_profile,
            video_codec: video.as_ref().and_then(|v| v.codec.clone()),
            audio_codec: audio_streams.first().and_then(|a| a.codec.clone()),
            audio_streams,
            subtitle_streams,
            proxy: self.proxy.clone(),
            audio_url: String::new(),
            decryption_key: String::new(),
        }
    }

    /// 演职人员：条目详情里的 `People` 字段。
    pub fn people(&self, item_id: &str) -> Result<Vec<Person>> {
        let item = self.item(routing::base(item_id))?;

        Ok(item
            .people
            .unwrap_or_default()
            .into_iter()
            .filter(|p| !p.name.is_empty())
            .map(|p| Person {
                image_path: p
                    .primary_image_tag
                    .as_deref()
                    .filter(|t| !t.is_empty())
                    .map(|_| format!("{}/Primary", p.id)),
                id: p.id,
                name: p.name,
                role: p.role.filter(|r| !r.is_empty()),
                job: p.kind.as_deref().and_then(job_label),
            })
            .collect())
    }

    /// 某个演员参演的作品：`/Items?PersonIds=<id>&Recursive=true`。
    pub fn person_works(&self, person_id: &str) -> Result<Vec<MediaItem>> {
        let user = self.user_id()?;
        let query = vec![
            ("PersonIds", person_id.to_string()),
            ("Recursive", "true".to_string()),
            ("IncludeItemTypes", "Movie,Series".to_string()),
            ("Fields", LIST_FIELDS.to_string()),
            ("SortBy", "ProductionYear,SortName".to_string()),
            ("SortOrder", "Descending".to_string()),
            ("Limit", "200".to_string()),
        ];

        let page: ItemQueryDto = self.get(&format!("/Users/{user}/Items"), &query)?;

        Ok(page.items.iter().map(|d| self.map_item(d)).collect())
    }

    /// 限定在一个库里搜索：沿用媒体库的递归参数，只加 `SearchTerm`。
    pub fn search_library(
        &self,
        library_id: &str,
        query: &str,
        page: i32,
        page_size: i32,
    ) -> Result<Paged<MediaItem>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Paged::empty(page, page_size));
        }
        let user = self.user_id()?;
        let mut params = Self::list_query(
            library_id,
            page,
            page_size,
            &Default::default(),
            ListMode::Library,
        );
        params.push(("SearchTerm", q.to_string()));
        params.push(("IncludeItemTypes", "Movie,Series,Episode".into()));
        let dto: ItemQueryDto = self.get(&format!("/Users/{user}/Items"), &params)?;
        Ok(Paged {
            items: dto.items.iter().map(|d| self.map_item(d)).collect(),
            total: dto.total_record_count,
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    /// 详情页「媒体信息」：一次 `PlaybackInfo` 就带全部轨道属性。
    pub fn media_info(&self, item_id: &str) -> Result<MediaInfo> {
        let (base, selector) = routing::split(item_id);
        let (item, playback) = self.fetch_detail_raw(base)?;
        let info = playback.unwrap_or_default();
        Ok(Self::build_media_info(selector, &item, &info))
    }

    /// 用已经取到的条目详情 + PlaybackInfo 拼媒体信息；`media_bundle` 复用同一份响应。
    fn build_media_info(
        selector: Option<&str>,
        item: &ItemDto,
        info: &PlaybackInfoDto,
    ) -> MediaInfo {
        let wanted = routing::field(selector, "media");
        let media = wanted
            .as_deref()
            .and_then(|id| info.media_sources.iter().find(|m| m.id == id).cloned())
            .or_else(|| info.media_sources.first().cloned())
            .unwrap_or_default();
        let path = media
            .path
            .clone()
            .or_else(|| item.path.clone())
            .filter(|p| !p.trim().is_empty());
        let streams = if media.media_streams.is_empty() {
            item.media_streams.clone().unwrap_or_default()
        } else {
            media.media_streams.clone()
        };

        let video = streams.iter().find(|s| s.kind == "Video").map(|v| {
            let label = [
                resolution_label(v).unwrap_or_default(),
                color_label(v).unwrap_or_else(|| "SDR".into()),
            ]
            .into_iter()
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join(" ");

            VideoInfo {
                title: (!label.is_empty()).then_some(label),
                codec: v.codec.clone().filter(|s| !s.is_empty()).map(|c| c.to_uppercase()),
                width: v.width,
                height: v.height,
                frame_rate: v.frame_rate.or(v.average_frame_rate),
                bit_rate: v.bit_rate,
                color_range: color_label(v).or_else(|| Some("SDR".into())),
                profile: v.profile.clone().filter(|s| !s.is_empty()),
                level: v.level,
                aspect_ratio: v.aspect_ratio.clone().filter(|s| !s.is_empty()),
                interlaced: Some(v.is_interlaced),
                bit_depth: v.bit_depth,
                pixel_format: v.pixel_format.clone().filter(|s| !s.is_empty()),
                dolby_vision: is_dolby_vision(v),
            }
        });

        let audios = streams
            .iter()
            .filter(|s| s.kind == "Audio")
            .map(|a| AudioInfo {
                title: a
                    .title
                    .clone()
                    .or_else(|| a.display_title.clone())
                    .filter(|s| !s.is_empty()),
                language: a
                    .language
                    .as_deref()
                    .and_then(language_label),
                codec: a.codec.clone().filter(|s| !s.is_empty()).map(|c| c.to_uppercase()),
                profile: a.profile.clone().filter(|s| !s.is_empty()),
                layout: a.channel_layout.clone().filter(|s| !s.is_empty()),
                bit_rate: a.bit_rate,
                channels: a.channels,
                sample_rate: a.sample_rate,
                is_default: a.is_default,
                is_external: a.is_external,
            })
            .collect();

        let subtitles = streams
            .iter()
            .filter(|s| s.kind == "Subtitle")
            .map(|t| SubtitleInfo {
                title: t
                    .title
                    .clone()
                    .or_else(|| t.display_title.clone())
                    .filter(|s| !s.is_empty()),
                language: t.language.as_deref().and_then(language_label),
                codec: t.codec.clone().filter(|s| !s.is_empty()).map(|c| c.to_uppercase()),
                format: None,
                is_default: t.is_default,
                is_bitmap: matches!(t.is_text_subtitle_stream, Some(false)),
                is_external: t.is_external,
            })
            .collect();

        let size_bytes = media.size.or(item.size).filter(|v| *v > 0);
        let added_at = item.date_created.as_deref().and_then(iso8601_to_unix);

        MediaInfo {
            path,
            size_bytes,
            added_at,
            video,
            audios,
            subtitles,
        }
    }

    /// 图片：`path` 形如 `{itemId}/Primary`、`{itemId}/Backdrop/0`、`{itemId}/Logo`。
    pub fn image_source(&self, path: &str) -> Result<ImageSource> {
        self.image_source_sized(path, 0)
    }

    /// `width` 是界面要的显示宽度（像素）；0 表示按用途取默认（海报 800 / 横图 1600）。
    pub fn image_source_sized(&self, path: &str, width: u32) -> Result<ImageSource> {
        let (item_id, kind) = path
            .split_once('/')
            .ok_or_else(|| {
                MediaError::Other(format!("{} 图片路径不合法：{path}", self.label))
            })?;

        let width = if width > 0 {
            width
        } else if kind.starts_with("Backdrop") {
            1600
        } else {
            800
        };

        Ok(ImageSource {
            url: format!(
                "{}/Items/{}/Images/{}?maxWidth={}&quality=90",
                self.base,
                percent_encode(item_id),
                kind,
                width
            ),
            headers: self.auth_headers(),
            proxy: self.proxy.clone(),
            object_id: None,
        })
    }

    fn fetch_detail_raw(
        &self,
        item_id: &str,
    ) -> Result<(ItemDto, Result<PlaybackInfoDto>)> {
        let item = self.item(item_id)?;
        // 条目详情本身就带 MediaSources（DETAIL_FIELDS 显式请求）：直接复用，
        // 起播 / 媒体信息不用再多等一次 POST PlaybackInfo 的往返。
        // 老服务端或个别版本不给时再退回原来的 PlaybackInfo。
        if !item.media_sources.is_empty() {
            let playback = Ok(PlaybackInfoDto {
                media_sources: item.media_sources.clone(),
            });
            return Ok((item, playback));
        }
        let user = self.user_id()?;
        let playback: Result<PlaybackInfoDto> = self.post_json(
            &format!("/Items/{item_id}/PlaybackInfo"),
            &serde_json::json!({ "UserId": user }),
        );
        Ok((item, playback))
    }

    fn item(&self, item_id: &str) -> Result<ItemDto> {
        let user = self.user_id()?;
        let item_id = routing::base(item_id);
        let query = vec![("Fields", DETAIL_FIELDS.to_string())];
        self.get(&format!("/Users/{user}/Items/{item_id}"), &query)
    }

    fn map_item(&self, d: &ItemDto) -> MediaItem {
        let kind = map_kind(&d.item_type);
        let user = d.user_data.as_ref();

        let duration = d.run_time_ticks.unwrap_or(0).max(0) / TICKS_PER_SECOND;
        let position = user
            .map(|u| u.playback_position_ticks.max(0) / TICKS_PER_SECOND)
            .unwrap_or(0);

        let progress = if duration > 0 {
            (position as f64 / duration as f64).clamp(0.0, 1.0)
        } else {
            user.and_then(|u| u.played_percentage)
                .map(|v| (v / 100.0).clamp(0.0, 1.0))
                .unwrap_or(0.0)
        };

        // Season 的标题常常是「第 1 季」或空，用季号补一个可读的名字。
        let title = if d.name.trim().is_empty() {
            match (kind, d.index_number) {
                (MediaKind::Season, Some(n)) => format!("第 {n} 季"),
                (MediaKind::Episode, Some(n)) => format!("第 {n} 集"),
                _ => "(未命名)".to_string(),
            }
        } else {
            d.name.clone()
        };

        MediaItem {
            id: d.id.clone(),
            tmdb_id: matches!(kind, MediaKind::Movie | MediaKind::Series)
                .then(|| d.provider_ids.as_ref().and_then(|p| p.tmdb.clone()))
                .flatten()
                .filter(|s| !s.is_empty()),
            imdb_id: matches!(kind, MediaKind::Movie | MediaKind::Series)
                .then(|| d.provider_ids.as_ref().and_then(|p| p.imdb.clone()))
                .flatten()
                .filter(|s| !s.is_empty()),
            title,
            kind,
            source_id: self.id.clone(),
            poster_path: item_poster(d, kind),
            parent_id: d.parent_id.clone().filter(|s| !s.is_empty()),
            parent_title: d
                .series_name
                .clone()
                .or_else(|| d.season_name.clone())
                .filter(|s| !s.is_empty()),
            year: d.production_year,
            runtime_seconds: (duration > 0).then_some(duration as u64),
            progress,
            is_favorite: user.map(|u| u.is_favorite).unwrap_or(false),
            is_watched: user.map(|u| u.played),
            overview: d.overview.clone().filter(|s| !s.is_empty()),
            // 服务器 Items 响应自带 MediaStreams：取视频流高度给分辨率。
            // 以前这里恒 None，详情页「资源」卡 own 行拿不到分辨率、chip 空着。
            resolution: d.media_streams.as_deref()
                .and_then(|streams| streams.iter().find(|s| s.kind == "Video"))
                .and_then(resolution_label),
            last_played: user
                .and_then(|u| u.last_played_date.as_deref())
                .and_then(iso8601_to_unix),

            season_number: d.parent_index_number.filter(|v| *v > 0),
            episode_number: d.index_number.filter(|v| *v > 0),
            // 剧集自己的 RecursiveItemCount 是总集数，ChildCount 是季数。
            episode_count: matches!(kind, MediaKind::Series).then(|| d.recursive_item_count).flatten(),
            local_episode_count: matches!(kind, MediaKind::Series)
                .then(|| d.recursive_item_count)
                .flatten(),
            season_count: matches!(kind, MediaKind::Series).then(|| d.child_count).flatten(),
            rating: d.community_rating,
            release_date: d.premiere_date.as_deref().map(|s| s.chars().take(10).collect()),
            status: d.status.clone().filter(|s| !s.is_empty()),
            backdrop_path: has_backdrop(d).then(|| format!("{}/Backdrop/0", d.id)),
            group_key: None,
            single_child_id: None,
            sources: Vec::new(),
        }
    }

    fn auth_headers(&self) -> Vec<HttpHeader> {
        let mut headers = Vec::new();
        if let Some(token) = self.auth.token() {
            headers.push(HttpHeader {
                name: "X-Emby-Token".into(),
                value: token,
            });
        }
        // 部分 302 反代会拒绝缺少用户标识的播放请求；
        // 官方 Emby 忽略这个头，带上可兼容两条线路。
        if let Some(user_id) = &self.user_id {
            headers.push(HttpHeader {
                name: "X-Emby-User-Id".into(),
                value: user_id.clone(),
            });
        }
        headers
    }

    /// 客户端标识头。Emby 客户端用 `X-Emby-Authorization`、Jellyfin 用
    /// `Authorization`，两个都带上；有 token 时顺便写进 Token 字段。
    fn client_header(&self) -> String {
        self.client_header_with(self.auth.token())
    }

    /// 不带 token 的客户端标识头：登录 / 重登请求只带客户端信息。
    fn client_header_anonymous(&self) -> String {
        self.client_header_with(None)
    }

    fn client_header_with(&self, token: Option<String>) -> String {
        let mut header = format!(
            "MediaBrowser Client=\"DVPlayer\", Device=\"{}\", DeviceId=\"{}\", Version=\"{}\"",
            client_device(),
            self.id,
            client_version()
        );

        if let Some(token) = token {
            header.push_str(&format!(", Token=\"{token}\""));
        }

        header
    }

    fn url(&self, path: &str, query: &[(&str, String)]) -> String {
        if query.is_empty() {
            return format!("{}{}", self.base, path);
        }

        let qs = query
            .iter()
            .map(|(k, v)| format!("{}={}", percent_encode(k), percent_encode(v)))
            .collect::<Vec<_>>()
            .join("&");

        format!("{}{}?{}", self.base, path, qs)
    }

    fn send(
        &self,
        method: Method,
        path: &str,
        query: &[(&str, String)],
        body: Option<&serde_json::Value>,
    ) -> Result<String> {
        self.send_with_timeout(method, path, query, body, None)
    }

    fn send_with_timeout(
        &self,
        method: Method,
        path: &str,
        query: &[(&str, String)],
        body: Option<&serde_json::Value>,
        timeout: Option<Duration>,
    ) -> Result<String> {
        // 记下发请求时用的凭据版本号：401 后拿它判断凭据是否已被别人刷新。
        let version = self.auth.version();
        let result = self.send_once(method.clone(), path, query, body, timeout);

        // 鉴权类 401（token 被作废 / 过期）：重登一次，用新 token 重发原请求。
        // 部分定制服务端（实测）对「同 DeviceId 重新登录」
        // 会轮换 token 并立即作废旧 token，不自愈的话被顶掉后要一直错到手动重连。
        // 重登的收敛（同一实例只登一次）由 [`auth::Auth::recover`] 保证；
        // 重试自身不再自愈：一次请求最多重登一次，仍失败就报错。
        match result {
            Err(err) if auth::is_auth_error(&err) && !auth::login_busy() => {
                self.auth.recover(version, || self.relogin())?;
                self.send_once(method, path, query, body, timeout)
            }
            result => result,
        }
    }

    fn send_once(
        &self,
        method: Method,
        path: &str,
        query: &[(&str, String)],
        body: Option<&serde_json::Value>,
        timeout: Option<Duration>,
    ) -> Result<String> {
        let mut request = self.http.request(method, self.url(path, query));
        if let Some(timeout) = timeout {
            request = request.timeout(timeout);
        }
        let client = self.client_header();

        request = request
            .header("X-Emby-Authorization", client.clone())
            .header("Authorization", client);

        if let Some(token) = self.auth.token() {
            request = request.header("X-Emby-Token", token);
        }

        if let Some(body) = body {
            request = request
                .header("Content-Type", "application/json")
                .body(body.to_string());
        }

        let response = request.send().map_err(super::http_error)?;
        super::ensure_same_host(&response, &self.base)?;
        self.read_body(response)
    }

    fn read_body(&self, response: reqwest::blocking::Response) -> Result<String> {
        let status = response.status();
        let text = response.text()?;

        if !status.is_success() {
            // Emby 出错时给 `{"Error":"..."}`，Jellyfin 给 ProblemDetails。
            let message = serde_json::from_str::<serde_json::Value>(&text)
                .ok()
                .and_then(|v| {
                    v.get("Error")
                        .or_else(|| v.get("error"))
                        .or_else(|| v.get("Message"))
                        .and_then(|m| m.as_str())
                        .map(|s| s.to_string())
                })
                .unwrap_or_else(|| truncate(&text, 160));

            return Err(MediaError::Api {
                code: status.as_u16() as i64,
                msg: message,
            });
        }

        Ok(text)
    }

    /// 库统计：`/Items/Counts` 一次拿到电影 / 剧集数量。
    pub fn counts(&self) -> Result<crate::stats::SourceCounts> {
        let user = self.user_id()?.to_string();
        let text = self.send_with_timeout(
            Method::GET,
            "/Items/Counts",
            &[("UserId", user)],
            None,
            Some(crate::stats::FETCH_TIMEOUT),
        )?;
        parse_counts(&text, &self.label)
    }

    fn get<T: DeserializeOwned>(&self, path: &str, query: &[(&str, String)]) -> Result<T> {
        let text = self.send(Method::GET, path, query, None)?;
        serde_json::from_str(&text).map_err(|e| MediaError::Api {
            code: 0,
            msg: format!("{} 返回无法解析：{e}｜{}", self.label, truncate(&text, 160)),
        })
    }

    fn post_json<T: DeserializeOwned>(
        &self,
        path: &str,
        body: &serde_json::Value,
    ) -> Result<T> {
        let text = self.send(Method::POST, path, &[], Some(body))?;
        serde_json::from_str(&text).map_err(|e| MediaError::Api {
            code: 0,
            msg: format!("{} 返回无法解析：{e}｜{}", self.label, truncate(&text, 160)),
        })
    }

    fn post_empty(&self, path: &str, body: &serde_json::Value) -> Result<()> {
        self.send(Method::POST, path, &[], Some(body)).map(|_| ())
    }

    /// 收藏 / 取消收藏。
    pub fn set_favorite(&self, item_id: &str, favorite: bool) -> Result<()> {
        let item_id = routing::base(item_id);
        let user = self.user_id()?;
        let method = if favorite { Method::POST } else { Method::DELETE };
        self.send(
            method,
            &format!("/Users/{user}/FavoriteItems/{item_id}"),
            &[],
            None,
        )
        .map(|_| ())
    }

    /// 收藏列表：`Filters=IsFavorite`，跨库递归。
    pub fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        let user = self.user_id()?;
        let start = ((page.max(1) - 1) * page_size.max(1)).to_string();
        let query = vec![
            ("Recursive", "true".to_string()),
            ("Filters", "IsFavorite".to_string()),
            ("StartIndex", start),
            ("Limit", page_size.to_string()),
            ("Fields", LIST_FIELDS.to_string()),
            ("EnableImages", "true".to_string()),
            ("ImageTypeLimit", "1".to_string()),
            ("EnableImageTypes", "Primary,Backdrop".to_string()),
        ];

        let dto: ItemQueryDto = self.get(&format!("/Users/{user}/Items"), &query)?;
        Ok(Paged {
            total: dto.total_record_count,
            items: dto.items.iter().map(|d| self.map_item(d)).collect(),
            page,
            page_size,
            has_more: None, next_cursor: None, meta: None,
        })
    }

    /// 标记已观看 / 未观看。
    pub fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        let item_id = routing::base(item_id);
        let user = self.user_id()?;
        let method = if watched { Method::POST } else { Method::DELETE };
        self.send(
            method,
            &format!("/Users/{user}/PlayedItems/{item_id}"),
            &[],
            None,
        )
        .map(|_| ())
    }

    /// 移除观看记录：只清续播点，不动已看标记。
    pub fn remove_play_record(&self, item_id: &str) -> Result<()> {
        let item_id = routing::base(item_id);
        let user = self.user_id()?;
        // 不送 `Played: false`：那会把已看完的集改回未看。
        // 只把进度清零，UserData 的其他字段保持原样。
        let body = serde_json::json!({
            "PlaybackPositionTicks": 0,
        });
        self.send(
            Method::POST,
            &format!("/Users/{user}/Items/{item_id}/UserData"),
            &[],
            Some(&body),
        )
        .map(|_| ())
    }
}

impl MediaSource for EmbySource {
    fn kind(&self) -> &'static str {
        "emby"
    }

    fn name(&self) -> &str {
        &self.name
    }

    fn login(&mut self) -> Result<()> {
        EmbySource::login(self)
    }

    fn libraries(&self) -> Result<Vec<MediaLibrary>> {
        EmbySource::libraries(self)
    }

    fn counts(&self) -> Result<crate::stats::SourceCounts> {
        EmbySource::counts(self)
    }

    fn items(
        &self,
        library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        EmbySource::items(self, library_id, page, page_size, query)
    }

    fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        EmbySource::children(self, parent_id, page, page_size, query)
    }

    fn genres(&self, scope_id: &str) -> Result<Vec<Genre>> {
        EmbySource::genres(self, scope_id)
    }

    fn search(&self, query: &str) -> Result<Vec<MediaItem>> {
        EmbySource::search(self, query)
    }

    fn search_library(
        &self,
        library_id: &str,
        query: &str,
        page: i32,
        page_size: i32,
        _options: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        EmbySource::search_library(self, library_id, query, page, page_size)
    }

    fn detail(&self, item_id: &str) -> Result<MediaDetail> {
        EmbySource::detail(self, item_id)
    }

    fn records(&self) -> Result<Vec<PlayRecord>> {
        EmbySource::records(self)
    }

    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        EmbySource::report_progress(self, item_id, position, duration)
    }

    fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        EmbySource::report_stopped(self, item_id, position, duration)
    }

    fn set_favorite(&self, item_id: &str, favorite: bool) -> Result<()> {
        EmbySource::set_favorite(self, item_id, favorite)
    }

    fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        EmbySource::favorites(self, page, page_size)
    }

    fn set_watched(&self, item_id: &str, watched: bool) -> Result<()> {
        EmbySource::set_watched(self, item_id, watched)
    }

    fn remove_play_record(&self, item_id: &str) -> Result<()> {
        EmbySource::remove_play_record(self, item_id)
    }

    fn play_source(&self, item_id: &str) -> Result<PlaySource> {
        EmbySource::play_source(self, item_id)
    }

    fn versions(&self, item_id: &str) -> Result<Vec<ItemSource>> {
        EmbySource::versions(self, item_id)
    }

    fn media_info(&self, item_id: &str) -> Result<MediaInfo> {
        EmbySource::media_info(self, item_id)
    }

    /// 详情页一次取全：条目详情 + PlaybackInfo 只发一轮，轨道和播放源共用同一份响应
    /// （以前默认实现并发调 media_info / play_source，同一部片请求两遍）。
    fn media_bundle(&self, item_id: &str) -> Result<crate::models::MediaBundle> {
        let (base, selector) = routing::split(item_id);
        let Ok((item, playback)) = self.fetch_detail_raw(base) else {
            return Ok(crate::models::MediaBundle { info: None, play: None });
        };
        let fallback = PlaybackInfoDto::default();
        let info = Some(Self::build_media_info(
            selector,
            &item,
            playback.as_ref().unwrap_or(&fallback),
        ));
        let play = playback
            .ok()
            .map(|info| self.build_play_source(base, selector, &item, &info));
        Ok(crate::models::MediaBundle { info, play })
    }

    fn people(&self, item_id: &str) -> Result<Vec<Person>> {
        EmbySource::people(self, item_id)
    }

    fn person_works(&self, person_id: &str) -> Result<Vec<MediaItem>> {
        EmbySource::person_works(self, person_id)
    }

    fn image_source(&self, path: &str) -> Result<ImageSource> {
        EmbySource::image_source(self, path)
    }

    fn image_source_sized(&self, path: &str, width: u32) -> Result<ImageSource> {
        EmbySource::image_source_sized(self, path, width)
    }
}

// —— 响应结构 ——
//
// Emby 用 PascalCase；字段几乎都能缺省，所以一律 `default`，
// 少一个字段不至于整条解析失败。

/// 「显式 null」宽容反序列化：null 当类型默认值。
///
/// 公益 / 聚合类服务器（实测某 Emby 4.7 公益服）会忽略 `Fields` 参数返回
/// 全量 DTO，并把「没有值」的字段序列化成显式 `null`（`Genres: null`、
/// `Chapters: null` ……），标准 Emby 则整个省略这些字段。`#[serde(default)]`
/// 只覆盖「字段缺失」，不覆盖 `null`——严格类型会整条响应解析失败，
/// 调用方只能当「返回无法解析」报错。这个 helper 把 `null` 映射成
/// `T::default()`，其余值照常解析。jellyfin 的私有 DTO 同因，复用这里。
pub(super) fn null_as_default<'de, D, T>(deserializer: D) -> std::result::Result<T, D::Error>
where
    D: serde::Deserializer<'de>,
    T: Default + serde::de::DeserializeOwned,
{
    let value = serde_json::Value::deserialize(deserializer)?;
    if value.is_null() {
        return Ok(T::default());
    }
    serde_json::from_value(value).map_err(serde::de::Error::custom)
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct UserDto {
    #[serde(default)]
    id: String,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct ItemQueryDto {
    #[serde(default, deserialize_with = "null_as_default")]
    items: Vec<ItemDto>,
    #[serde(default, deserialize_with = "null_as_default")]
    total_record_count: i64,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct ItemDto {
    #[serde(default, deserialize_with = "null_as_default")]
    id: String,
    /// 文件 / 目录路径（`Fields=Path`），详情页「位置」用。
    #[serde(default)]
    path: Option<String>,
    /// 入库时间（ISO 8601），详情页「添加日期」用。
    #[serde(default)]
    date_created: Option<String>,
    /// 文件大小（字节）。有的版本只在 `MediaSources` 里给，两处都收。
    #[serde(default)]
    size: Option<u64>,
    #[serde(default, deserialize_with = "null_as_default")]
    name: String,
    #[serde(default, rename = "Type", deserialize_with = "null_as_default")]
    item_type: String,
    #[serde(default)]
    collection_type: Option<String>,
    #[serde(default)]
    original_title: Option<String>,
    #[serde(default)]
    overview: Option<String>,
    #[serde(default)]
    parent_id: Option<String>,
    #[serde(default)]
    series_id: Option<String>,
    #[serde(default)]
    series_name: Option<String>,
    #[serde(default)]
    season_name: Option<String>,
    #[serde(default)]
    index_number: Option<i32>,
    #[serde(default)]
    parent_index_number: Option<i32>,
    #[serde(default)]
    run_time_ticks: Option<i64>,
    #[serde(default)]
    production_year: Option<i32>,
    #[serde(default)]
    community_rating: Option<f64>,
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    premiere_date: Option<String>,
    #[serde(default)]
    child_count: Option<i32>,
    #[serde(default)]
    recursive_item_count: Option<i32>,
    #[serde(default)]
    user_data: Option<UserDataDto>,
    #[serde(default)]
    image_tags: Option<serde_json::Map<String, serde_json::Value>>,
    #[serde(default)]
    backdrop_image_tags: Option<Vec<String>>,
    #[serde(default)]
    media_streams: Option<Vec<StreamDto>>,
    /// 条目详情带出的可播放版本（`Fields=MediaSources`）。有值时
    /// fetch_detail_raw 直接复用，不再多打一次 PlaybackInfo。
    #[serde(default, deserialize_with = "null_as_default")]
    media_sources: Vec<MediaSourceDto>,
    #[serde(default)]
    people: Option<Vec<PersonDto>>,
    #[serde(default)]
    provider_ids: Option<ProviderIdsDto>,
    /// 风格名数组（`Genres`），详情页 genre 行用；源没给就为空。
    /// 聚合类服务器会显式给 `null`（实测），按空数组处理。
    #[serde(default, deserialize_with = "null_as_default")]
    genres: Vec<String>,
}

/// 服务器刮削时记下的外部库 id（Emby / Jellyfin 都有）。
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct ProviderIdsDto {
    #[serde(default)]
    tmdb: Option<String>,
    #[serde(default)]
    imdb: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct PersonDto {
    #[serde(default)]
    id: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    role: Option<String>,
    #[serde(default, rename = "Type")]
    kind: Option<String>,
    #[serde(default)]
    primary_image_tag: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct UserDataDto {
    #[serde(default, deserialize_with = "null_as_default")]
    playback_position_ticks: i64,
    #[serde(default, deserialize_with = "null_as_default")]
    played: bool,
    #[serde(default, deserialize_with = "null_as_default")]
    is_favorite: bool,
    #[serde(default)]
    played_percentage: Option<f64>,
    #[serde(default)]
    last_played_date: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct PlaybackInfoDto {
    #[serde(default)]
    media_sources: Vec<MediaSourceDto>,
}

/// 版本标签：`4K · HEVC · DV · MKV · 78.6 GB`，有服务器命名就放最前。
fn version_label(media: &MediaSourceDto) -> Option<String> {
    let mut parts: Vec<String> = Vec::new();
    if let Some(name) = media.name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        parts.push(name.to_string());
    }
    if let Some(video) = media.media_streams.iter().find(|s| s.kind == "Video") {
        if let Some(res) = resolution_label(video) {
            parts.push(res);
        }
        if let Some(codec) = video.codec.as_deref().filter(|s| !s.is_empty()) {
            parts.push(codec.to_ascii_uppercase());
        }
        if let Some(hdr) = color_label(video) {
            parts.push(hdr);
        }
    }
    if let Some(container) = media.container.as_deref().filter(|s| !s.is_empty()) {
        parts.push(container.to_ascii_uppercase());
    }
    if let Some(size) = media.size.filter(|s| *s > 0) {
        parts.push(format!("{:.1} GB", size as f64 / 1e9));
    }
    let label = parts.join(" · ");
    (!label.is_empty()).then_some(label)
}

/// 版本行上的清晰度；拿不到就 None（界面不显示，不猜）。
fn source_resolution(media: &MediaSourceDto) -> Option<String> {
    media
        .media_streams
        .iter()
        .find(|s| s.kind == "Video")
        .and_then(resolution_label)
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct MediaSourceDto {
    #[serde(default)]
    id: String,
    #[serde(default)]
    path: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    container: Option<String>,
    /// 文件大小（字节）。
    #[serde(default)]
    size: Option<u64>,
    #[serde(default)]
    run_time_ticks: Option<i64>,
    #[serde(default, deserialize_with = "null_as_default")]
    media_streams: Vec<StreamDto>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "PascalCase")]
struct StreamDto {
    #[serde(default)]
    index: i32,
    #[serde(default, rename = "Type")]
    kind: String,
    #[serde(default)]
    codec: Option<String>,
    #[serde(default)]
    language: Option<String>,
    #[serde(default)]
    channels: Option<i32>,
    #[serde(default)]
    profile: Option<String>,
    #[serde(default)]
    is_default: bool,
    #[serde(default)]
    is_external: bool,
    #[serde(default)]
    is_text_subtitle_stream: Option<bool>,
    #[serde(default)]
    height: Option<i32>,
    #[serde(default)]
    color_transfer: Option<String>,
    #[serde(default)]
    video_range_type: Option<String>,
    #[serde(default)]
    dolby_vision_profile: Option<i32>,
    // Jellyfin 官方 API 把 DV profile 数字叫 `DvProfile`（没有
    // `DolbyVisionProfile`）；两个字段名都读，见 `dv_profile_number`。
    #[serde(default)]
    dv_profile: Option<i32>,
    // —— 详情页「媒体信息」要的字段，Emby / Jellyfin 都给全 ——
    #[serde(default)]
    width: Option<i32>,
    #[serde(default)]
    frame_rate: Option<f64>,
    #[serde(default)]
    average_frame_rate: Option<f64>,
    #[serde(default)]
    bit_rate: Option<i64>,
    #[serde(default)]
    level: Option<f64>,
    #[serde(default)]
    is_interlaced: bool,
    #[serde(default)]
    bit_depth: Option<i32>,
    #[serde(default)]
    pixel_format: Option<String>,
    #[serde(default)]
    aspect_ratio: Option<String>,
    #[serde(default)]
    sample_rate: Option<i32>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    display_title: Option<String>,
    #[serde(default)]
    channel_layout: Option<String>,
}

impl StreamDto {
    /// DV profile 数字：优先 `DolbyVisionProfile`（保持原有语义），
    /// 退到 Jellyfin 官方字段 `DvProfile`；0 一律当缺失。
    fn dv_profile_number(&self) -> Option<i32> {
        self.dolby_vision_profile
            .filter(|p| *p > 0)
            .or_else(|| self.dv_profile.filter(|p| *p > 0))
    }
}

// —— 映射与解析 ——

fn map_kind(raw: &str) -> MediaKind {
    match raw {
        "Movie" => MediaKind::Movie,
        "Series" => MediaKind::Series,
        "Season" => MediaKind::Season,
        "Episode" => MediaKind::Episode,
        "Video" | "MusicVideo" | "Trailer" => MediaKind::Video,
        "Folder" | "BoxSet" | "CollectionFolder" | "PhotoAlbum" => MediaKind::Folder,
        _ => MediaKind::Unknown,
    }
}

fn has_image(item: &ItemDto, kind: &str) -> bool {
    item.image_tags
        .as_ref()
        .map(|tags| tags.contains_key(kind))
        .unwrap_or(false)
}

/// 合集（BoxSet）常常只有 backdrop、没有 Primary 海报。用 backdrop 当封面，
/// 别让卡片只剩一块渐变占位。
fn item_poster(item: &ItemDto, kind: MediaKind) -> Option<String> {
    if has_image(item, "Primary") {
        return Some(format!("{}/Primary", item.id));
    }
    if kind == MediaKind::Folder && has_backdrop(item) {
        return Some(format!("{}/Backdrop/0", item.id));
    }
    None
}

fn has_backdrop(item: &ItemDto) -> bool {
    item.backdrop_image_tags
        .as_ref()
        .map(|tags| !tags.is_empty())
        .unwrap_or(false)
}

fn resolution_label(video: &StreamDto) -> Option<String> {
    let height = video.height?;
    let label = match height {
        2000.. => "2160p",
        1000..=1999 => "1080p",
        700..=999 => "720p",
        500..=699 => "576p",
        _ => "480p",
    };
    Some(label.to_string())
}

/// HDR 标签：优先用服务器给的 `VideoRangeType`，没有再按色彩参数猜。
fn color_label(video: &StreamDto) -> Option<String> {
    // DV fourcc 补服务器 range 声明的漏：VideoRangeType 会撒谎（字段缺失或
    // 报 SDR、流实为 DV），dvh1 / dvhe / dvav / dav1 是元数据层仅剩的可信信号。range 已声明
    // DOVI* 家族时走下面的原分支（含 DOVIInvalid 口径），行为不变。
    let range_is_dovi = video
        .video_range_type
        .as_deref()
        .is_some_and(is_dovi_video_range);
    if !range_is_dovi && video.codec.as_deref().is_some_and(is_dv_codec) {
        return Some(dv_label(video.dv_profile_number()));
    }

    if let Some(range) = video.video_range_type.as_deref().filter(|r| !r.is_empty()) {
        // DOVI* 全家族（含 DOVIWith*）与 DV 判定（is_dovi_video_range）走同一
        // 前缀匹配，归一成 Dolby Vision 口径显示：枚举原始串（DOVIWithEL 等）
        // 用户不可读，也和各端 chip 的缩写口径对不上，不再透出。
        if is_dovi_video_range(range) {
            // DOVIInvalid 是无效 DV 配置：profile 数字可得也不附注，退回通用
            // 标签，不误导。
            if range.eq_ignore_ascii_case("DOVIInvalid") {
                return Some(dv_label(None));
            }
            return Some(dv_label(video.dv_profile_number()));
        }
        return match range {
            "HDR10" | "HDR10Plus" | "HLG" => Some(range.to_string()),
            "SDR" | "Unknown" => None,
            other => Some(other.to_string()),
        };
    }

    if let Some(profile) = video.dv_profile_number() {
        return Some(dv_label(Some(profile)));
    }

    let transfer = video.color_transfer.as_deref().unwrap_or_default();
    if transfer.eq_ignore_ascii_case("smpte2084") {
        return Some("HDR10".into());
    }
    if transfer.eq_ignore_ascii_case("arib-std-b67") {
        return Some("HLG".into());
    }

    None
}

/// Dolby Vision 显示口径：措辞与飞牛面板的「Dolby Vision」对齐；profile 数字
/// 可得时附「 P{n}」（如「Dolby Vision P7」）提升信息量。手机 chip 的
/// shortColorRange 把含 "dolby" 的串缩写成 "DV"，各端口径因此一致。
fn dv_label(profile: Option<i32>) -> String {
    match profile {
        Some(profile) => format!("Dolby Vision P{profile}"),
        None => "Dolby Vision".into(),
    }
}

/// Jellyfin 官方 VideoRangeType 的 DV 取值是一个 DOVI* 家族（DOVI、
/// DOVIWithEL、DOVIWithHDR10、DOVIWithHLG、DOVIWithSDR、DOVIWithHDR10Plus、
/// DOVIWithELHDR10Plus、DOVIInvalid），精确匹配 "DOVI" 只命中 P5/P10，
/// 用前缀匹配覆盖全家族；SDR / HDR10 / HDR10Plus / HLG 等非 DV 枚举不以
/// DOVI 开头，不受影响。
fn is_dovi_video_range(range: &str) -> bool {
    range
        .get(..4)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("DOVI"))
}

/// DV 判定：VideoRangeType 属于 DOVI* 家族，或 profile 数字大于 0，
/// 或 codec 是 DV 专用 fourcc（[is_dv_codec]）。
fn is_dolby_vision(video: &StreamDto) -> bool {
    video
        .video_range_type
        .as_deref()
        .is_some_and(is_dovi_video_range)
        || video.dv_profile_number().is_some()
        || video.codec.as_deref().is_some_and(is_dv_codec)
}

/// DV 专用 codec fourcc（容器里的 sample entry 名）：`dvh1`（P7 / P8 的 BL）、
/// `dvhe`（P5 起的 MP4）、`dvav`（AVC 基底，derived from avc3）、`dav1`
/// （AV1 基底，consistent with av01）。服务器的 VideoRangeType
/// 会撒谎（字段缺失或报 SDR、流实为 DV），这时 fourcc 是元数据层仅剩的可信 DV 信号：
/// DV 标志据此恢复为真，播放端（Android 壳层）据此触发码流头尾探测，面板
/// 口径也归一到 DV。
fn is_dv_codec(codec: &str) -> bool {
    matches!(
        codec.to_ascii_lowercase().as_str(),
        "dvh1" | "dvhe" | "dvav" | "dav1",
    )
}

/// `PlaySessionId`：32 位十六进制，拿纳秒时间戳凑一个够用的。
fn new_session_id() -> String {
    use std::time::{SystemTime, UNIX_EPOCH};

    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);

    format!("{nanos:032x}")
}

fn truncate(text: &str, limit: usize) -> String {
    if text.chars().count() <= limit {
        return text.to_string();
    }
    text.chars().take(limit).collect::<String>() + "…"
}

/// `/Items/Counts` 的解析。字段缺省表示服务器不提供该项，两个都没有算失败。
fn parse_counts(text: &str, label: &str) -> Result<crate::stats::SourceCounts> {
    #[derive(Deserialize)]
    #[serde(rename_all = "PascalCase")]
    struct CountsDto {
        #[serde(default)]
        movie_count: Option<u64>,
        #[serde(default)]
        series_count: Option<u64>,
    }

    let dto: CountsDto = serde_json::from_str(text).map_err(|error| MediaError::Api {
        code: 0,
        msg: format!("{label} 统计接口返回无法解析：{error}"),
    })?;
    let counts = crate::stats::SourceCounts::new(dto.movie_count, dto.series_count);
    if counts.is_empty() {
        return Err(MediaError::Other(format!("{label} 没有返回库统计")));
    }
    Ok(counts)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn source() -> EmbySource {
        EmbySource::new(
            "emby-1".into(),
            "Emby".into(),
            "Emby".into(),
            "http://127.0.0.1:8096".into(),
            String::new(),
            String::new(),
            String::new(),
        )
    }

    #[test]
    fn item_json_maps_to_the_shared_model() {
        let json = r#"{
            "Id": "abc123",
            "Name": "第 3 集",
            "Type": "Episode",
            "SeriesName": "某剧",
            "SeriesId": "series-9",
            "IndexNumber": 3,
            "ParentIndexNumber": 1,
            "RunTimeTicks": 1500000000,
            "ImageTags": { "Primary": "t1" },
            "BackdropImageTags": ["b1"],
            "UserData": {
                "PlaybackPositionTicks": 300000000,
                "IsFavorite": true,
                "Played": true,
                "LastPlayedDate": "2026-11-19T12:00:00.0000000Z"
            }
        }"#;

        let dto: ItemDto = serde_json::from_str(json).unwrap();
        let item = source().map_item(&dto);

        assert_eq!(item.id, "abc123");
        assert_eq!(item.kind, MediaKind::Episode);
        assert_eq!(item.season_number, Some(1));
        assert_eq!(item.episode_number, Some(3));
        assert_eq!(item.runtime_seconds, Some(150));
        assert!((item.progress - 0.2).abs() < 0.0001);
        assert!(item.is_favorite);
        assert_eq!(item.is_watched, Some(true));
        assert_eq!(item.poster_path.as_deref(), Some("abc123/Primary"));
        assert_eq!(item.backdrop_path.as_deref(), Some("abc123/Backdrop/0"));
        assert_eq!(item.last_played, iso8601_to_unix("2026-11-19T12:00:00Z"));
        assert_eq!(item.parent_title.as_deref(), Some("某剧"));
        assert_eq!(dto.series_id.as_deref(), Some("series-9"));
    }

    #[test]
    fn series_counts_come_from_child_and_recursive_counts() {
        let json = r#"{
            "Id": "s1",
            "Name": "某剧",
            "Type": "Series",
            "ChildCount": 3,
            "RecursiveItemCount": 26
        }"#;

        let dto: ItemDto = serde_json::from_str(json).unwrap();
        let item = source().map_item(&dto);

        assert_eq!(item.season_count, Some(3));
        assert_eq!(item.episode_count, Some(26));
        assert_eq!(item.local_episode_count, Some(26));
    }

    #[test]
    fn hdr_and_dv_are_labelled_from_streams() {
        let hdr = StreamDto {
            kind: "Video".into(),
            height: Some(2160),
            video_range_type: Some("HDR10".into()),
            ..Default::default()
        };
        assert_eq!(resolution_label(&hdr).as_deref(), Some("2160p"));
        assert_eq!(color_label(&hdr).as_deref(), Some("HDR10"));

        let dv = StreamDto {
            kind: "Video".into(),
            video_range_type: Some("DOVI".into()),
            dolby_vision_profile: Some(8),
            ..Default::default()
        };
        assert_eq!(color_label(&dv).as_deref(), Some("Dolby Vision P8"));

        let sdr = StreamDto {
            kind: "Video".into(),
            height: Some(1080),
            ..Default::default()
        };
        assert_eq!(color_label(&sdr), None);
    }

    #[test]
    fn dv_profile_reads_both_field_names() {
        // Jellyfin 官方字段名 DvProfile
        let jellyfin_style: StreamDto =
            serde_json::from_str(r#"{"Type": "Video", "DvProfile": 8}"#).unwrap();
        assert_eq!(jellyfin_style.dv_profile_number(), Some(8));

        // DolbyVisionProfile（原有字段名）
        let legacy: StreamDto =
            serde_json::from_str(r#"{"Type": "Video", "DolbyVisionProfile": 5}"#).unwrap();
        assert_eq!(legacy.dv_profile_number(), Some(5));

        // 两者都有：DolbyVisionProfile 优先
        let both: StreamDto = serde_json::from_str(
            r#"{"Type": "Video", "DolbyVisionProfile": 5, "DvProfile": 8}"#,
        )
        .unwrap();
        assert_eq!(both.dv_profile_number(), Some(5));

        // 两者都有且 DolbyVisionProfile 为 0（当缺失）：退到 DvProfile
        let legacy_zero: StreamDto = serde_json::from_str(
            r#"{"Type": "Video", "DolbyVisionProfile": 0, "DvProfile": 8}"#,
        )
        .unwrap();
        assert_eq!(legacy_zero.dv_profile_number(), Some(8));

        // 都没有：None
        let none: StreamDto = serde_json::from_str(r#"{"Type": "Video"}"#).unwrap();
        assert_eq!(none.dv_profile_number(), None);
    }

    #[test]
    fn dovi_detection_uses_prefix_and_covers_all_official_enums() {
        // Jellyfin 官方 DOVI* 家族全部判 DV
        for range in [
            "DOVI",
            "DOVIWithEL",
            "DOVIWithHDR10",
            "DOVIWithHLG",
            "DOVIWithSDR",
            "DOVIWithHDR10Plus",
            "DOVIWithELHDR10Plus",
            "DOVIInvalid",
        ] {
            assert!(is_dovi_video_range(range), "{range} 应判为 DV");
            let video = StreamDto {
                kind: "Video".into(),
                video_range_type: Some(range.to_string()),
                ..Default::default()
            };
            assert!(is_dolby_vision(&video), "{range} 的 DV 标志应为 true");
        }

        // 非 DV 枚举不受影响
        for range in ["HDR10", "HDR10Plus", "HLG", "SDR", "Unknown"] {
            assert!(!is_dovi_video_range(range), "{range} 不应判为 DV");
            let video = StreamDto {
                kind: "Video".into(),
                video_range_type: Some(range.to_string()),
                ..Default::default()
            };
            assert!(!is_dolby_vision(&video), "{range} 的 DV 标志应为 false");
        }

        // 大小写不敏感
        assert!(is_dovi_video_range("doviwithel"));

        // 没有 range 字符串、只有 profile 数字 > 0 时仍是 DV
        let profile_only: StreamDto =
            serde_json::from_str(r#"{"Type": "Video", "DvProfile": 7}"#).unwrap();
        assert!(is_dolby_vision(&profile_only));
    }

    /// 服务器元数据撒谎的组合：VideoRangeType 报 SDR、流实为 DV。此时 range
    /// 与 profile 都不可信，DV 专用 fourcc 是仅剩的信号；播放端靠它把条目送进
    /// 起播前码流探测（DolbyVisionProbe.needsRemoteProbe），面板口径也归一 DV。
    #[test]
    fn dv_codec_fourcc_covers_lying_sdr_manifest() {
        // 服务器报 SDR + dvh1：判 DV，显示口径归一 Dolby Vision。
        let lying: StreamDto = serde_json::from_str(
            r#"{"Type": "Video", "VideoRangeType": "SDR", "Codec": "dvh1"}"#,
        )
        .unwrap();
        assert!(is_dolby_vision(&lying), "SDR + dvh1 应判为 DV");
        assert_eq!(color_label(&lying).as_deref(), Some("Dolby Vision"));

        // dvhe + profile 数字：附「 P7」。
        let lying_p7: StreamDto = serde_json::from_str(
            r#"{"Type": "Video", "VideoRangeType": "SDR", "Codec": "dvhe", "DvProfile": 7}"#,
        )
        .unwrap();
        assert!(is_dolby_vision(&lying_p7));
        assert_eq!(
            color_label(&lying_p7).as_deref(),
            Some("Dolby Vision P7"),
        );

        // AVC 基底的 DV。
        let lying_avc: StreamDto = StreamDto {
            kind: "Video".into(),
            codec: Some("dvav".into()),
            ..Default::default()
        };
        assert!(is_dolby_vision(&lying_avc));

        // AV1 基底的 DV。
        let lying_av1: StreamDto = StreamDto {
            kind: "Video".into(),
            codec: Some("dav1".into()),
            ..Default::default()
        };
        assert!(is_dolby_vision(&lying_av1));

        // 大小写不敏感（有的服务器给大写 fourcc）。
        let upper: StreamDto = StreamDto {
            kind: "Video".into(),
            codec: Some("DVH1".into()),
            ..Default::default()
        };
        assert!(is_dolby_vision(&upper));

        // 普通 HEVC / H.264 不受影响：服务器报 SDR 就是 SDR，不多判。
        for codec in ["hevc", "hvc1", "hev1", "h264", "av1"] {
            let plain: StreamDto = StreamDto {
                kind: "Video".into(),
                codec: Some(codec.to_string()),
                video_range_type: Some("SDR".into()),
                ..Default::default()
            };
            assert!(!is_dolby_vision(&plain), "{codec} 不应判为 DV");
            assert_eq!(color_label(&plain).as_deref(), None, "{codec} 显示口径不变");
        }

        // range 已声明 DOVI* 家族时 fourcc 不改变行为（原分支口径不变）。
        let dovi_range: StreamDto = StreamDto {
            kind: "Video".into(),
            codec: Some("dvh1".into()),
            video_range_type: Some("DOVIInvalid".into()),
            dolby_vision_profile: Some(7),
            ..Default::default()
        };
        assert!(is_dolby_vision(&dovi_range));
        assert_eq!(
            color_label(&dovi_range).as_deref(),
            Some("Dolby Vision"),
            "DOVIInvalid 口径不变：不附 profile",
        );
    }

    /// 显示口径：DOVI* 全 8 枚举统一归一成 Dolby Vision，不透出枚举原始串；
    /// profile 可得时附「 P{n}」；DOVIInvalid 是无效配置，数字可得也退回
    /// 通用标签不误导。
    #[test]
    fn dovi_family_display_is_unified() {
        for range in [
            "DOVI",
            "DOVIWithEL",
            "DOVIWithHDR10",
            "DOVIWithHLG",
            "DOVIWithSDR",
            "DOVIWithHDR10Plus",
            "DOVIWithELHDR10Plus",
            "DOVIInvalid",
        ] {
            // profile 不可得：通用标签。
            let without_profile = StreamDto {
                kind: "Video".into(),
                video_range_type: Some(range.to_string()),
                ..Default::default()
            };
            assert_eq!(
                color_label(&without_profile).as_deref(),
                Some("Dolby Vision"),
                "{range} 无 profile 应退回通用标签"
            );

            // profile 可得：DOVIInvalid 不附注，其余附「 P7」。
            let with_profile = StreamDto {
                kind: "Video".into(),
                video_range_type: Some(range.to_string()),
                dolby_vision_profile: Some(7),
                ..Default::default()
            };
            let expected = if range == "DOVIInvalid" {
                "Dolby Vision"
            } else {
                "Dolby Vision P7"
            };
            assert_eq!(
                color_label(&with_profile).as_deref(),
                Some(expected),
                "{range} 带 profile 的显示"
            );
        }

        // 大小写不敏感：与判定的前缀匹配口径一致。
        let lower = StreamDto {
            kind: "Video".into(),
            video_range_type: Some("doviwithel".into()),
            dolby_vision_profile: Some(7),
            ..Default::default()
        };
        assert_eq!(color_label(&lower).as_deref(), Some("Dolby Vision P7"));
    }

    /// 显示回归：非 DV 枚举与空字段行为不变。
    #[test]
    fn non_dovi_display_unchanged() {
        for (range, expected) in [
            ("HDR10", Some("HDR10")),
            ("HDR10Plus", Some("HDR10Plus")),
            ("HLG", Some("HLG")),
            ("SDR", None),
            ("Unknown", None),
        ] {
            let video = StreamDto {
                kind: "Video".into(),
                video_range_type: Some(range.to_string()),
                ..Default::default()
            };
            assert_eq!(
                color_label(&video).as_deref(),
                expected,
                "{range} 显示应不变"
            );
        }

        // 没有 range 也没有 profile：None（面板侧走探测 / 未提供回退）。
        let empty = StreamDto {
            kind: "Video".into(),
            ..Default::default()
        };
        assert_eq!(color_label(&empty), None);
    }

    /// 没有 range 字符串、只有 profile 数字时与 DOVI* 家族同口径：可得附注，
    /// 0 当缺失不透出 DV 标签。
    #[test]
    fn profile_only_display_matches_family() {
        let with_profile: StreamDto =
            serde_json::from_str(r#"{"Type": "Video", "DvProfile": 7}"#).unwrap();
        assert_eq!(
            color_label(&with_profile).as_deref(),
            Some("Dolby Vision P7")
        );

        let zero: StreamDto = serde_json::from_str(r#"{"Type": "Video", "DvProfile": 0}"#).unwrap();
        assert_eq!(color_label(&zero), None, "0 当缺失，不透出 DV 标签");
    }

    #[test]
    fn ticks_and_dates_split_correctly() {
        assert_eq!(iso8601_to_unix("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(
            iso8601_to_unix("2024-02-29T23:59:59.0000000Z"),
            Some(1_709_251_199)
        );
        assert_eq!(iso8601_to_unix("nope"), None);
    }

    #[test]
    fn image_path_splits_into_item_and_kind() {
        let image = source().image_source("abc/Backdrop/0").unwrap();
        assert!(image.url.contains("/Items/abc/Images/Backdrop/0"));
        assert!(image.url.contains("maxWidth=1600"));
        assert!(source().image_source("abc").is_err());
    }

    #[test]
    fn auth_headers_include_token_and_user_id() {
        let mut emby = source();
        emby.auth.set("test-key".into());
        emby.user_id = Some("user-1".into());

        let headers = emby.auth_headers();

        assert!(headers
            .iter()
            .any(|h| h.name == "X-Emby-Token" && h.value == "test-key"));
        assert!(headers
            .iter()
            .any(|h| h.name == "X-Emby-User-Id" && h.value == "user-1"));
    }

    fn param<'a>(query: &'a [(&'static str, String)], name: &str) -> Option<&'a str> {
        query
            .iter()
            .find(|(key, _)| *key == name)
            .map(|(_, value)| value.as_str())
    }

    #[test]
    fn library_list_flattens_scraped_media_by_default() {
        let query =
            EmbySource::list_query("library-1", 1, 60, &ListQuery::default(), ListMode::Library);

        assert_eq!(param(&query, "ParentId"), Some("library-1"));
        assert_eq!(param(&query, "Recursive"), Some("true"));
        assert_eq!(
            param(&query, "IncludeItemTypes"),
            Some("Movie,Series,Video,MusicVideo,Trailer")
        );
        assert_eq!(param(&query, "GroupItemsIntoCollections"), Some("false"));
        assert_eq!(param(&query, "CollapseBoxSetItems"), Some("false"));
    }

    #[test]
    fn tv_category_recurses_and_only_returns_series() {
        let query = EmbySource::list_query(
            "library-1",
            1,
            60,
            &ListQuery {
                kinds: vec!["tv".into(), "series".into()],
                ..Default::default()
            },
            ListMode::Library,
        );

        assert_eq!(param(&query, "Recursive"), Some("true"));
        assert_eq!(param(&query, "IncludeItemTypes"), Some("Series"));
    }

    #[test]
    fn movie_category_recurses_and_only_returns_movies() {
        let query = EmbySource::list_query(
            "library-1",
            1,
            60,
            &ListQuery {
                kinds: vec!["movie".into()],
                ..Default::default()
            },
            ListMode::Library,
        );

        assert_eq!(param(&query, "Recursive"), Some("true"));
        assert_eq!(param(&query, "IncludeItemTypes"), Some("Movie"));
    }

    #[test]
    fn folder_category_stays_on_direct_folders() {
        let query = EmbySource::list_query(
            "library-1",
            1,
            60,
            &ListQuery {
                kinds: vec!["folder".into()],
                ..Default::default()
            },
            ListMode::Library,
        );

        assert_eq!(param(&query, "Recursive"), Some("false"));
        assert_eq!(
            param(&query, "IncludeItemTypes"),
            Some("Folder,BoxSet,CollectionFolder")
        );
        assert_eq!(param(&query, "GroupItemsIntoCollections"), None);
        assert_eq!(param(&query, "CollapseBoxSetItems"), None);
    }

    #[test]
    fn children_keep_the_direct_series_season_episode_hierarchy() {
        let query =
            EmbySource::list_query("series-1", 1, 60, &ListQuery::default(), ListMode::Children);

        assert_eq!(param(&query, "ParentId"), Some("series-1"));
        assert_eq!(param(&query, "Recursive"), Some("false"));
        assert_eq!(param(&query, "IncludeItemTypes"), None);
        assert_eq!(param(&query, "GroupItemsIntoCollections"), None);
        assert_eq!(param(&query, "CollapseBoxSetItems"), None);
    }

    #[test]
    fn whole_series_episodes_recurse_by_season_then_episode() {
        let query = EmbySource::list_query(
            "series-1",
            1,
            100,
            &ListQuery {
                kinds: vec!["episode".into()],
                sort: Some("episode".into()),
                recursive: true,
                ..Default::default()
            },
            ListMode::Children,
        );

        assert_eq!(param(&query, "ParentId"), Some("series-1"));
        assert_eq!(param(&query, "Recursive"), Some("true"));
        assert_eq!(param(&query, "IncludeItemTypes"), Some("Episode"));
        // DateCreated 次级唯一键：同集多版本（排序键相同）时分页才稳定，
        // 不再跨页重复/遗漏（见 list_query 的注释）。
        assert_eq!(
            param(&query, "SortBy"),
            Some("ParentIndexNumber,IndexNumber,DateCreated")
        );
        assert_eq!(param(&query, "EnableUserData"), Some("true"));
    }

    #[test]
    fn items_http_request_recurses_and_returns_scraped_series() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::thread;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = Vec::new();
            let mut buffer = [0_u8; 1024];
            loop {
                let read = stream.read(&mut buffer).unwrap();
                if read == 0 {
                    break;
                }
                request.extend_from_slice(&buffer[..read]);
                if request.windows(4).any(|window| window == b"\r\n\r\n") {
                    break;
                }
            }

            let body = r#"{
                "Items": [{
                    "Id": "series-in-folder",
                    "Name": "目录里的剧",
                    "Type": "Series"
                }],
                "TotalRecordCount": 1
            }"#;
            write!(
                stream,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            )
            .unwrap();

            String::from_utf8(request).unwrap()
        });

        let mut emby = source();
        emby.base = format!("http://{address}");
        emby.user_id = Some("user-1".into());
        emby.auth.set("test-key".into());

        let page = emby
            .items("library-1", 1, 60, &ListQuery::default())
            .unwrap();
        let request = server.join().unwrap();

        assert!(request.starts_with("GET /Users/user-1/Items?"));
        assert!(request.contains("ParentId=library-1"));
        assert!(request.contains("Recursive=true"));
        assert!(request.contains("IncludeItemTypes=Movie%2CSeries%2CVideo%2CMusicVideo%2CTrailer"));
        assert!(request.contains("GroupItemsIntoCollections=false"));
        assert!(request.contains("CollapseBoxSetItems=false"));
        assert_eq!(page.total, 1);
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].id, "series-in-folder");
        assert_eq!(page.items[0].kind, MediaKind::Series);
    }

    #[test]
    fn placeholder_name_uses_the_public_server_name() {
        use std::io::{Read, Write};
        use std::net::TcpListener;
        use std::thread;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut request = Vec::new();
            let mut buffer = [0_u8; 1024];
            loop {
                let read = stream.read(&mut buffer).unwrap();
                if read == 0 {
                    break;
                }
                request.extend_from_slice(&buffer[..read]);
                if request.windows(4).any(|window| window == b"\r\n\r\n") {
                    break;
                }
            }

            let body = r#"{"ServerName":"StevenEmby","Id":"server-1"}"#;
            write!(
                stream,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            )
            .unwrap();

            String::from_utf8(request).unwrap()
        });

        let mut emby = source();
        emby.base = format!("http://{address}");
        emby.adopt_public_name();
        let request = server.join().unwrap();

        assert!(request.starts_with("GET /System/Info/Public "));
        assert_eq!(emby.name, "StevenEmby");
    }

    #[test]
    fn a_name_the_user_chose_is_never_overwritten() {
        let mut emby = source();
        emby.name = "我的媒体库".into();
        emby.base = "http://127.0.0.1:1".into();

        emby.adopt_public_name();

        assert_eq!(emby.name, "我的媒体库");
    }

    #[test]
    fn a_collection_without_a_primary_poster_falls_back_to_its_backdrop() {
        let json = r#"{
            "Id": "boxset-1",
            "Name": "合集",
            "Type": "BoxSet",
            "BackdropImageTags": ["b1"]
        }"#;

        let dto: ItemDto = serde_json::from_str(json).unwrap();
        let item = source().map_item(&dto);

        assert_eq!(item.kind, MediaKind::Folder);
        assert_eq!(item.poster_path.as_deref(), Some("boxset-1/Backdrop/0"));
    }

    #[test]
    fn a_collection_keeps_its_primary_poster_when_it_has_one() {
        let json = r#"{
            "Id": "boxset-2",
            "Name": "合集",
            "Type": "BoxSet",
            "ImageTags": { "Primary": "p1" },
            "BackdropImageTags": ["b1"]
        }"#;

        let dto: ItemDto = serde_json::from_str(json).unwrap();
        let item = source().map_item(&dto);

        assert_eq!(item.poster_path.as_deref(), Some("boxset-2/Primary"));
    }

    #[test]
    fn a_movie_without_a_poster_stays_empty() {
        let json = r#"{
            "Id": "movie-1",
            "Name": "某片",
            "Type": "Movie",
            "BackdropImageTags": ["b1"]
        }"#;

        let dto: ItemDto = serde_json::from_str(json).unwrap();
        let item = source().map_item(&dto);

        // 电影没有 Primary 时界面用 backdrop 单独一格，不能把背景图当竖版海报。
        assert_eq!(item.poster_path, None);
    }

    #[test]
    fn counts_map_movie_and_series_numbers() {
        let counts = parse_counts(r#"{"MovieCount": 8963, "SeriesCount": 6132}"#, "Emby").unwrap();
        assert_eq!(counts.movies, Some(8963));
        assert_eq!(counts.series, Some(6132));

        // 服务器只给其中一项时保留另一项，不要凭空补 0。
        let partial = parse_counts(r#"{"MovieCount": 12}"#, "Emby").unwrap();
        assert_eq!(partial.movies, Some(12));
        assert_eq!(partial.series, None);

        assert!(parse_counts(r#"{"EpisodeCount": 9}"#, "Emby").is_err());
        assert!(parse_counts("not json", "Emby").is_err());
    }

    // —— 季集专用接口 `GET /Shows/{series}/Episodes?SeasonId=` ——

    /// 按脚本依次应答的迷你 HTTP 服务器（读取完整请求头与 Content-Length 请求体）。
    fn mock_server(
        responses: Vec<(&'static str, String)>,
    ) -> (std::net::SocketAddr, std::sync::mpsc::Receiver<Vec<String>>) {
        use std::io::{Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let mut requests = Vec::new();
            for (status, body) in responses {
                let (mut stream, _) = listener.accept().unwrap();
                let mut request = Vec::new();
                let mut buffer = [0_u8; 1024];
                loop {
                    let read = stream.read(&mut buffer).unwrap();
                    assert!(read > 0, "请求没读完连接就断了");
                    request.extend_from_slice(&buffer[..read]);
                    if let Some(end) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                        let headers = String::from_utf8_lossy(&request[..end]);
                        let content_length = headers
                            .lines()
                            .find_map(|line| {
                                let (name, value) = line.split_once(':')?;
                                name.eq_ignore_ascii_case("content-length")
                                    .then(|| value.trim().parse::<usize>().unwrap_or(0))
                            })
                            .unwrap_or(0);
                        let total = end + 4 + content_length;
                        while request.len() < total {
                            let read = stream.read(&mut buffer).unwrap();
                            assert!(read > 0, "请求体没读完连接就断了");
                            request.extend_from_slice(&buffer[..read]);
                        }
                        break;
                    }
                }
                requests.push(String::from_utf8_lossy(&request).into_owned());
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

    // —— 401 自愈：token 被同 DeviceId 重登顶掉后，自动重登一次并重试 ——
    //
    // 部分定制服务端（实测）对「同 DeviceId 重新登录」
    // 会轮换 token 并立即作废旧 token。浏览中的实例被顶掉后，下一个请求
    // 必须透明恢复（状态机见 [`crate::sources::auth`]）。

    /// 有状态的 mock 服务器：登录端点按次序发 token；受保护端点只认当前
    /// 有效 token（旧 token → 401），模拟「同 DeviceId 重登顶掉旧 token」
    /// 的服务端行为。`relogin_ok = false` 时第二次登录也失败（重登失败
    /// 路径）；第三次及以后的登录一律 500（客户端若陷入登录风暴在此截断）。
    fn rotating_mock(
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
                //（登录是 POST，带体）。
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

                let (status, body) = if first_line.contains("/Users/AuthenticateByName") {
                    logins += 1;
                    match logins {
                        1 => {
                            *mock_valid.lock().unwrap() = "old-token".into();
                            (
                                "200 OK",
                                r#"{"AccessToken":"old-token","User":{"Id":"user-1"}}"#
                                    .to_string(),
                            )
                        }
                        2 if relogin_ok => {
                            *mock_valid.lock().unwrap() = "new-token".into();
                            (
                                "200 OK",
                                r#"{"AccessToken":"new-token","User":{"Id":"user-1"}}"#
                                    .to_string(),
                            )
                        }
                        2 => (
                            "401 Unauthorized",
                            r#"{"Error":"Invalid credentials"}"#.to_string(),
                        ),
                        _ => (
                            "500 Internal Server Error",
                            r#"{"Error":"login budget exhausted"}"#.to_string(),
                        ),
                    }
                } else {
                    // Emby 的 token 走 `X-Emby-Token` 头：只认当前有效 token。
                    let presented = header_value(&headers, "x-emby-token");
                    if presented == *mock_valid.lock().unwrap() {
                        (
                            "200 OK",
                            r#"{"Items":[],"TotalRecordCount":0}"#.to_string(),
                        )
                    } else {
                        (
                            "401 Unauthorized",
                            r#"{"Error":"Invalid access token"}"#.to_string(),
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

    /// 大小写不敏感地取请求头里的值。
    fn header_value(headers: &str, name: &str) -> String {
        headers
            .lines()
            .find_map(|line| {
                let (key, value) = line.split_once(':')?;
                key.eq_ignore_ascii_case(name).then(|| value.trim().to_string())
            })
            .unwrap_or_default()
    }

    /// 数一数收到的请求里有几次登录。
    fn count_logins(requests: &[String]) -> usize {
        requests
            .iter()
            .filter(|text| text.contains("/Users/AuthenticateByName"))
            .count()
    }

    /// 判断一段请求文本里某个头的值（大小写不敏感）。
    fn has_header(request: &str, name: &str, value: &str) -> bool {
        request.lines().any(|line| {
            line.split_once(':').is_some_and(|(key, val)| {
                key.eq_ignore_ascii_case(name) && val.trim() == value
            })
        })
    }

    /// 没有片长的条目照旧丢弃（进度算不了，界面也显示不了「看到了哪」）。
    #[test]
    fn records_drop_items_without_runtime() {
        let body = serde_json::json!({
            "Items": [
                {
                    "Id": "m1",
                    "Name": "没片长",
                    "Type": "Movie",
                    "UserData": { "PlaybackPositionTicks": 1000000000i64 }
                },
                {
                    "Id": "m2",
                    "Name": "有片长",
                    "Type": "Movie",
                    "RunTimeTicks": 72000000000i64,
                    "UserData": { "PlaybackPositionTicks": 9000000000i64 }
                }
            ],
            "TotalRecordCount": 2
        })
        .to_string();
        let (address, _rx) = mock_server(vec![("200 OK", body)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        let records = src.records().unwrap();
        let ids: Vec<&str> = records.iter().map(|r| r.item_id.as_str()).collect();
        assert_eq!(ids, vec!["m2"]);
    }

    /// 聚合 / 公益类服务器实测形态：服务器忽略 `Fields` 返回全量 DTO，
    /// 把「没有值」的字段序列化成显式 `null`（`Genres: null` 等）。
    /// `#[serde(default)]` 只覆盖字段缺失，严格 `Vec<String>` 遇到 `null`
    /// 会整条解析失败——继续观看因此静默空白。修复后 null 字段按默认值，
    /// 其余字段照常解析。
    #[test]
    fn item_json_tolerates_explicit_nulls_from_aggregate_servers() {
        let json = r#"{
            "Id": "movie-1",
            "Name": "某电影",
            "Type": "Movie",
            "RunTimeTicks": 72000000000,
            "ProductionYear": 2024,
            "Genres": null,
            "Chapters": null,
            "ProviderIds": null,
            "Studios": null,
            "Taglines": null,
            "RemoteTrailers": null,
            "MediaSources": null,
            "UserData": {
                "PlaybackPositionTicks": 9000000000,
                "Played": null,
                "IsFavorite": null,
                "LastPlayedDate": "2026-12-20T12:00:00.0000000Z"
            }
        }"#;

        let dto: ItemDto = serde_json::from_str(json).unwrap();
        assert_eq!(dto.id, "movie-1");
        assert_eq!(dto.name, "某电影");
        assert!(dto.genres.is_empty(), "Genres: null 应按空数组");
        assert!(dto.media_sources.is_empty(), "MediaSources: null 应按空数组");
        assert_eq!(dto.run_time_ticks, Some(72000000000));
        assert_eq!(dto.production_year, Some(2024));
        let nested: ItemDto = serde_json::from_str(
            r#"{"Id":"movie-2","MediaSources":[{"Id":"src-1","MediaStreams":null}]}"#,
        )
        .unwrap();
        assert_eq!(nested.media_sources.len(), 1);
        assert!(
            nested.media_sources[0].media_streams.is_empty(),
            "MediaStreams: null 应按空数组"
        );
        let user = dto.user_data.expect("UserData 应解析");
        assert_eq!(user.playback_position_ticks, 9000000000);
        assert!(!user.played, "Played: null 应按 false");
        assert!(!user.is_favorite, "IsFavorite: null 应按 false");
        assert_eq!(
            user.last_played_date.as_deref(),
            Some("2026-12-20T12:00:00.0000000Z")
        );

        // 外壳字段也宽容：Items / TotalRecordCount 给 null 不炸整条。
        let envelope: ItemQueryDto =
            serde_json::from_str(r#"{"Items": null, "TotalRecordCount": null}"#).unwrap();
        assert!(envelope.items.is_empty());
        assert_eq!(envelope.total_record_count, 0);
    }

    /// 聚合服 null 形态端到端：Resume 响应带 `Genres: null` 等显式 null
    /// 字段，records() 必须照常解析出记录（修复前整条解析失败 → 界面空白）。
    #[test]
    fn records_parse_resume_responses_with_explicit_nulls() {
        let body = serde_json::json!({
            "Items": [{
                "Id": "movie-1",
                "Name": "某电影",
                "Type": "Movie",
                "RunTimeTicks": 72000000000i64,
                "Genres": null,
                "ProviderIds": null,
                "UserData": {
                    "PlaybackPositionTicks": 9000000000i64,
                    "Played": null,
                    "IsFavorite": null,
                    "LastPlayedDate": "2026-12-20T12:00:00.0000000Z"
                }
            }],
            "TotalRecordCount": 1
        })
        .to_string();
        let (address, _rx) = mock_server(vec![("200 OK", body)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        let records = src.records().unwrap();
        assert_eq!(records.len(), 1, "null 字段不应拖垮整条响应");
        assert_eq!(records[0].item_id, "movie-1");
        assert_eq!(records[0].position_seconds, 900);
        assert_eq!(records[0].duration_seconds, 7200);
        assert_eq!(records[0].last_played, iso8601_to_unix("2026-12-20T12:00:00Z"));
    }

    /// Emby ≥ 4.8.1 的门控：`UserData.LastPlayedDate` 只有在请求 Fields 里
    /// 显式点名 `UserDataLastPlayedDate` 才返回。钉住 records() 的查询带上
    /// 它——没带的话「最后播放」恒为 None，源卡片只能停在旧快照上，显示层
    /// 修不出服务器没给的字段。
    #[test]
    fn records_requests_last_played_date_field() {
        let body = serde_json::json!({"Items": [], "TotalRecordCount": 0}).to_string();
        let (address, rx) = mock_server(vec![("200 OK", body)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        assert!(src.records().unwrap().is_empty());
        let requests = wait_requests(rx);
        assert!(
            requests[0].contains("UserDataLastPlayedDate"),
            "records() 应显式请求 UserDataLastPlayedDate：{}",
            requests[0],
        );
    }

    /// 列表与详情两张字段表都必须显式含 `UserDataLastPlayedDate`：防止日后
    /// 精简字段表时把它悄悄裁掉（详情路径的「最后播放」展示也靠它）。
    #[test]
    fn field_tables_request_last_played_date() {
        assert!(LIST_FIELDS.contains("UserDataLastPlayedDate"));
        assert!(DETAIL_FIELDS.contains("UserDataLastPlayedDate"));
    }

    /// 回归：服务器把 `LastPlayedDate` 回成带时区偏移的本地时间（如 `+08:00`）时，
    /// 必须折算回 UTC。此前这一路走忽略偏移的解析，本地时间被当 UTC，得到一个
    /// 「未来」时间戳；界面把未来时间 clamp 成 0 就显示「刚刚」——哪怕什么都没播。
    /// 只回纯 UTC（`Z`）的服务器不受影响，所以两台 Emby 会一个显示「刚刚」一个正常。
    #[test]
    fn records_last_played_date_with_offset_is_converted_to_utc() {
        let body = serde_json::json!({
            "Items": [{
                "Id": "movie-1",
                "Name": "某电影",
                "Type": "Movie",
                "RunTimeTicks": 72000000000i64,
                "UserData": {
                    "PlaybackPositionTicks": 9000000000i64,
                    "LastPlayedDate": "2026-12-20T20:00:00+08:00"
                }
            }],
            "TotalRecordCount": 1
        })
        .to_string();
        let (address, _rx) = mock_server(vec![("200 OK", body)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        let records = src.records().unwrap();
        assert_eq!(records.len(), 1);
        // 2026-12-20T20:00:00+08:00 == 2026-12-20T12:00:00Z：必须等于它的 UTC 形态。
        assert_eq!(
            records[0].last_played,
            iso8601_to_unix("2026-12-20T12:00:00Z"),
            "带 +08:00 偏移的 LastPlayedDate 应换算成 UTC"
        );
        // 不能等于「忽略偏移」的错解（会把本地时间当 UTC，凭空多 8 小时成未来时间）。
        assert_ne!(
            records[0].last_played,
            iso8601_to_unix("2026-12-20T20:00:00Z"),
            "不能把本地时间当 UTC（否则成未来时间，界面显示「刚刚」）"
        );
    }

    /// token 被同 DeviceId 重登顶掉（服务器只认新 token）后：下一个请求
    /// 401 → 自动重登一次 → 用新 token 重发成功。登录总数恰为 2
    /// （初次 + 重登），不再有第三次。
    #[test]
    fn rotated_token_triggers_one_relogin_and_retries() {
        let (address, valid, requests) = rotating_mock(true);
        let mut src = EmbySource::new(
            "emby-1".into(),
            "Test".into(),
            "Emby".into(),
            address,
            "tester".into(),
            "secret".into(),
            String::new(),
        );
        src.login().unwrap();
        assert_eq!(src.auth.token().as_deref(), Some("old-token"));

        // 模拟别的实例同 DeviceId 重新登录：服务器轮换 token、旧 token 作废。
        *valid.lock().unwrap() = "rotated-by-someone-else".into();

        // 旧 token 必然被拒（mock 只认当前有效 token），成功只可能来自
        // 自动重登 + 重试。
        assert!(src.libraries().is_ok());
        assert_eq!(src.auth.token().as_deref(), Some("new-token"));

        let lines = requests.lock().unwrap().clone();
        assert_eq!(
            count_logins(&lines),
            2,
            "初次登录 + 一次重登，不能再多：{lines:?}"
        );
        let views: Vec<&String> = lines
            .iter()
            .filter(|text| text.contains("/Views"))
            .collect();
        assert_eq!(views.len(), 2, "原请求 401 + 新 token 重发");
        assert!(
            has_header(views[1], "x-emby-token", "new-token"),
            "重发必须带新 token：{}",
            views[1]
        );
    }

    /// 重登失败（服务器一直拒绝）：错误原样上抛，登录数停在 2
    /// （初次 + 一次失败的重登），不会各自再发起新一轮登录。
    #[test]
    fn failed_relogin_surfaces_the_error_without_a_login_storm() {
        let (address, valid, requests) = rotating_mock(false);
        let mut src = EmbySource::new(
            "emby-1".into(),
            "Test".into(),
            "Emby".into(),
            address,
            "tester".into(),
            "secret".into(),
            String::new(),
        );
        src.login().unwrap();
        *valid.lock().unwrap() = "rotated-by-someone-else".into();

        let err = src.libraries().unwrap_err().to_string();
        assert!(
            err.contains("Invalid credentials"),
            "重登失败应原样上抛：{err}"
        );
        assert_eq!(
            count_logins(&requests.lock().unwrap()),
            2,
            "重登失败后不再发起新一轮登录"
        );
    }

    /// 缓存里已有季 → 剧集映射时，children 直接走专用接口；UserData 的
    /// 已看 / 进度字段一个不能丢。
    #[test]
    fn children_uses_the_dedicated_season_endpoint_when_the_cache_is_warm() {
        let body = serde_json::json!({
            "Items": [
                {
                    "Id": "ep-1",
                    "Name": "第 1 集",
                    "Type": "Episode",
                    "SeriesId": "series-1",
                    "ParentId": "season-1",
                    "IndexNumber": 1,
                    "ParentIndexNumber": 1,
                    "RunTimeTicks": 27000000000i64,
                    "ImageTags": { "Primary": "t1" },
                    "UserData": { "Played": true, "PlaybackPositionTicks": 0 }
                },
                {
                    "Id": "ep-2",
                    "Name": "第 2 集",
                    "Type": "Episode",
                    "SeriesId": "series-1",
                    "ParentId": "season-1",
                    "IndexNumber": 2,
                    "ParentIndexNumber": 1,
                    "RunTimeTicks": 28000000000i64,
                    "UserData": { "Played": false, "PlaybackPositionTicks": 6000000000i64 }
                }
            ],
            "TotalRecordCount": 2
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", body)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());
        src.season_series
            .lock()
            .unwrap()
            .insert("season-1".into(), "series-1".into());

        let paged = src
            .children("season-1", 1, 80, &ListQuery::default())
            .unwrap();
        let requests = wait_requests(rx);

        assert_eq!(paged.items.len(), 2);
        assert_eq!(paged.total, 2);
        assert_eq!(paged.items[0].kind, MediaKind::Episode);
        assert_eq!(paged.items[0].is_watched, Some(true));
        // Emby 映射的既有口径：进度来自 PlaybackPositionTicks（已看但 ticks=0
        // 时进度为 0，已看状态走 is_watched）；专用接口必须原样保留UserData。
        assert!(paged.items[0].progress.abs() < f64::EPSILON);
        assert_eq!(paged.items[1].is_watched, Some(false));
        // 6000000000 ticks = 600 秒，片长 28000000000 ticks = 2800 秒。
        let expected = 600.0 / 2800.0;
        assert!(
            (paged.items[1].progress - expected).abs() < 1e-9,
            "续播进度来自 UserData.PlaybackPositionTicks"
        );

        assert!(requests[0].starts_with("GET /Shows/series-1/Episodes?"));
        assert!(requests[0].contains("SeasonId=season-1"));
        // 字段集与通用列表路径对齐：UserData 必须在 Fields 里。
        assert!(requests[0].contains("Fields=Overview%2CProductionYear%2CRunTimeTicks%2CUserData"));
        assert!(requests[0].contains("EnableUserData=true"));
    }

    /// 老服务器没有专用端点（404）时回退通用 `/Users/{uid}/Items` 路径，
    /// 并把季映射丢掉（不再反复试坏端点）。
    #[test]
    fn children_falls_back_to_the_generic_path_when_the_dedicated_endpoint_is_missing() {
        let generic = serde_json::json!({
            "Items": [
                { "Id": "ep-1", "Name": "第 1 集", "Type": "Episode", "IndexNumber": 1 }
            ],
            "TotalRecordCount": 1
        })
        .to_string();
        let (address, rx) = mock_server(vec![
            ("404 Not Found", r#"{"Error":"Not found"}"#.to_string()),
            ("200 OK", generic),
        ]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());
        src.season_series
            .lock()
            .unwrap()
            .insert("season-1".into(), "series-1".into());

        let paged = src
            .children("season-1", 1, 80, &ListQuery::default())
            .unwrap();
        let requests = wait_requests(rx);

        assert_eq!(paged.items.len(), 1);
        assert_eq!(paged.items[0].id, "ep-1");
        assert!(requests[0].starts_with("GET /Shows/series-1/Episodes?"));
        assert!(requests[1].starts_with("GET /Users/user-1/Items?"));
        assert!(requests[1].contains("ParentId=season-1"));
        assert!(
            src.season_series.lock().unwrap().is_empty(),
            "专用接口失败后应丢掉季映射"
        );
    }

    /// 缓存没命中时先轻量探测父条目类型：是季就记下映射并走专用接口，
    /// 一次会话内后续取集不再探测。
    #[test]
    fn children_probes_an_unknown_parent_then_uses_the_dedicated_endpoint() {
        let probe = serde_json::json!({
            "Id": "season-x",
            "Type": "Season",
            "SeriesId": "series-9",
            "ParentId": "series-9"
        })
        .to_string();
        let episodes = serde_json::json!({
            "Items": [
                { "Id": "ep-9", "Name": "第 9 集", "Type": "Episode", "IndexNumber": 9 }
            ],
            "TotalRecordCount": 1
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", probe), ("200 OK", episodes)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        let paged = src
            .children("season-x", 1, 80, &ListQuery::default())
            .unwrap();
        let requests = wait_requests(rx);

        assert_eq!(paged.items.len(), 1);
        assert_eq!(paged.items[0].id, "ep-9");
        assert!(requests[0].starts_with("GET /Users/user-1/Items/season-x?"));
        assert!(requests[0].contains("Fields=Type%2CSeriesId%2CParentId"));
        assert!(requests[1].starts_with("GET /Shows/series-9/Episodes?"));
        assert!(requests[1].contains("SeasonId=season-x"));
        assert_eq!(
            src.season_series.lock().unwrap().get("season-x").map(String::as_str),
            Some("series-9"),
            "探测结果应进缓存"
        );
    }

    /// 列剧集子项拿到季条目时，顺手把季 → 剧集映射填进缓存（零额外请求）。
    #[test]
    fn listing_a_series_fills_the_season_cache() {
        // children(series) 第一次会探测父条目类型（不是季），然后才走通用路径。
        let probe = serde_json::json!({
            "Id": "series-1",
            "Type": "Series",
            "SeriesId": "series-1"
        })
        .to_string();
        let seasons = serde_json::json!({
            "Items": [
                { "Id": "season-1", "Name": "第 1 季", "Type": "Season", "ParentId": "series-1", "IndexNumber": 1 },
                { "Id": "season-2", "Name": "", "Type": "Season", "SeriesId": "series-1", "IndexNumber": 2 }
            ],
            "TotalRecordCount": 2
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", probe), ("200 OK", seasons)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        let paged = src
            .children("series-1", 1, 80, &ListQuery::default())
            .unwrap();
        wait_requests(rx);

        assert_eq!(paged.items.len(), 2);
        let cache = src.season_series.lock().unwrap();
        assert_eq!(cache.get("season-1").map(String::as_str), Some("series-1"));
        assert_eq!(cache.get("season-2").map(String::as_str), Some("series-1"));
    }

    /// 探测发现父条目不是季（比如剧集本身）时记下不再探测，走通用路径。
    #[test]
    fn a_non_season_parent_is_never_probed_again() {
        let probe = serde_json::json!({
            "Id": "series-1",
            "Type": "Series",
            "SeriesId": "series-1"
        })
        .to_string();
        let seasons = serde_json::json!({
            "Items": [
                { "Id": "season-1", "Name": "第 1 季", "Type": "Season", "ParentId": "series-1" }
            ],
            "TotalRecordCount": 1
        })
        .to_string();
        // 第二次 children 直接通用路径，不再有探测请求。
        let (address, rx) = mock_server(vec![("200 OK", probe), ("200 OK", seasons.clone()), ("200 OK", seasons)]);

        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());

        src.children("series-1", 1, 80, &ListQuery::default()).unwrap();
        src.children("series-1", 1, 80, &ListQuery::default()).unwrap();
        let requests = wait_requests(rx);

        assert_eq!(requests.len(), 3);
        assert!(requests[0].contains("/Items/series-1?"));
        assert!(requests[1].starts_with("GET /Users/user-1/Items?"));
        assert!(requests[2].starts_with("GET /Users/user-1/Items?"));
        assert!(
            !requests[2].contains("/Items/series-1?"),
            "非季 id 应进负缓存，不再探测"
        );
    }

    // —— 真服务器对照（联网冒烟，默认跳过，CI 不联网）——
    //
    // 用法：cargo test -p dvplayer-media --lib live_dedicated -- --ignored --nocapture
    // 从本机 DvPlayer settings.json 读 Emby 源；凭据只进内存，不打印不落盘。
    // 用配置里真实的源 id 作 DeviceId：与用户 app 同一设备，不占服务器设备槽位。

    #[test]
    #[ignore = "network: needs a configured Emby source and cargo test -- --ignored"]
    fn live_dedicated_episodes_match_the_generic_path() {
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
            .find(|s| s["kind"] == "emby")
            .expect("settings 里没有 Emby 源")
            .clone();

        // 用配置里真实的源 id 作设备标识：与用户 app 同一 DeviceId，
        // 不额外占服务器设备槽位（只读查询，不影响 app 的播放会话）。
        let mut emby = EmbySource::new(
            source["id"].as_str().unwrap_or("live-probe").to_string(),
            "live".into(),
            "Emby".into(),
            source["base"].as_str().unwrap_or_default().to_string(),
            source["username"].as_str().unwrap_or_default().to_string(),
            source["password"].as_str().unwrap_or_default().to_string(),
            source["proxy"].as_str().unwrap_or_default().to_string(),
        );
        emby.login().expect("登录失败");
        println!("登录成功：{}", emby.name);

        // 找一部多季剧（遍历所有库）。
        let libraries = emby.libraries().expect("libraries");
        let mut series_item = None;
        'libs: for library in &libraries {
            for page in 1..=5 {
                let paged = match emby.items(&library.id, page, 60, &ListQuery::default()) {
                    Ok(paged) => paged,
                    Err(_) => break,
                };
                for item in &paged.items {
                    if item.kind == MediaKind::Series && item.season_count.unwrap_or(0) >= 2 {
                        series_item = Some(item.clone());
                        break 'libs;
                    }
                }
                if !paged.has_more() {
                    break;
                }
            }
        }
        let series_item = series_item.expect("所有库里都没找到多季剧");
        println!(
            "剧：{}（id={}，季数={}）",
            series_item.title,
            series_item.id,
            series_item.season_count.unwrap_or(0)
        );

        // 列季（顺手把季 → 剧集映射填进缓存），挑集最多的一季。
        let seasons = emby
            .children(&series_item.id, 1, 60, &ListQuery::default())
            .expect("children(series)");
        assert!(!seasons.items.is_empty(), "这部剧没有季");
        let mut biggest = (seasons.items[0].id.clone(), -1_i64);
        for season in &seasons.items {
            let probe = emby
                .list(&season.id, 1, 1, &ListQuery::default(), ListMode::Children)
                .expect("season total");
            if probe.total > biggest.1 {
                biggest = (season.id.clone(), probe.total);
            }
        }
        let (season_id, season_total) = biggest;
        println!("选季：{season_id}，集数≈{season_total}");

        compare_season(&mut emby, &series_item.id, &season_id);
    }

    /// 对一季做「通用逐页 vs 专用一次 vs 集成 children」三方对照：
    /// 计时、id 一致性、UserData 逐集比对。
    fn compare_season(emby: &mut EmbySource, series_id: &str, season_id: &str) {
        use std::time::Instant;
        let page_size = 80;
        let query = ListQuery::default();

        // 基线：通用路径逐页取全（模拟三端 UI 的翻页口径）。
        let started = Instant::now();
        let mut generic_items: Vec<MediaItem> = Vec::new();
        let mut page = 1;
        let mut generic_requests = 0;
        loop {
            let paged = emby
                .list(season_id, page, page_size, &query, ListMode::Children)
                .expect("通用路径");
            generic_requests += 1;
            generic_items.extend(paged.items.iter().cloned());
            if paged.items.len() < page_size as usize || generic_items.len() as i64 >= paged.total {
                break;
            }
            page += 1;
            if page > 30 {
                panic!("通用路径翻页超过 30 页");
            }
        }
        let generic_ms = started.elapsed().as_millis();

        // 专用接口直调（干净计时）。
        let started = Instant::now();
        let dedicated = emby
            .shows_episodes(series_id, season_id, 1, page_size)
            .expect("专用接口");
        let dedicated_ms = started.elapsed().as_millis();

        // 集成路径：children(season) 应命中缓存走专用接口。
        let started = Instant::now();
        let integrated = emby
            .children(season_id, 1, page_size, &query)
            .expect("children(season)");
        let integrated_ms = started.elapsed().as_millis();

        // 结果一致性：id 集合一致。
        let ids = |items: &[MediaItem]| -> Vec<String> {
            let mut ids: Vec<String> = items.iter().map(|i| i.id.clone()).collect();
            ids.sort();
            ids
        };
        assert_eq!(ids(&generic_items), ids(&dedicated.items), "id 集合不一致");
        assert_eq!(ids(&generic_items), ids(&integrated.items), "集成路径 id 不一致");

        println!(
            "耗时：通用 {} 集 / {} 请求 / {} ms；专用 {} 集 / 1 请求 / {} ms；集成 children {} ms",
            generic_items.len(),
            generic_requests,
            generic_ms,
            dedicated.items.len(),
            dedicated_ms,
            integrated_ms
        );
        println!(
            "字段抽查（通用 vs 专用）：已看 {} vs {}；有进度 {} vs {}；watched 可见 {} vs {}",
            watched_count(&generic_items),
            watched_count(&dedicated.items),
            progress_count(&generic_items),
            progress_count(&dedicated.items),
            watched_visible(&generic_items),
            watched_visible(&dedicated.items),
        );

        // 逐集比对已看标记与进度：专用接口不能丢 UserData。
        let generic_map: std::collections::HashMap<&str, (Option<bool>, f64)> = generic_items
            .iter()
            .map(|i| (i.id.as_str(), (i.is_watched, i.progress)))
            .collect();
        let mut compared = 0;
        for item in &dedicated.items {
            let Some(&(watched, progress)) = generic_map.get(item.id.as_str()) else {
                continue;
            };
            assert_eq!(item.is_watched, watched, "集 {} 已看标记不一致", item.id);
            assert!(
                (item.progress - progress).abs() < 1e-6,
                "集 {} 进度不一致：{} vs {}",
                item.id,
                item.progress,
                progress
            );
            compared += 1;
        }
        assert_eq!(compared, generic_items.len(), "比对覆盖不全");
        println!("逐集 UserData 比对通过（{compared} 集）");
    }

    fn watched_count(items: &[MediaItem]) -> usize {
        items.iter().filter(|i| i.is_watched == Some(true)).count()
    }

    fn progress_count(items: &[MediaItem]) -> usize {
        items.iter().filter(|i| i.progress > 0.0).count()
    }

    fn watched_visible(items: &[MediaItem]) -> usize {
        items.iter().filter(|i| i.is_watched.is_some()).count()
    }

    // —— 真机探测：继续观看 Resume 端点与 null 形态解析（联网冒烟，默认跳过，CI 不联网）——
    //
    // 用法：cargo test -p dvplayer-media --lib live_records_probe -- --ignored --nocapture
    // 从本机 DvPlayer settings.json 读 Emby 源；凭据只进内存，不打印不落盘。
    // 用配置里真实的源 id 作 DeviceId：与用户 app 同一设备，不占服务器设备槽位。
    // DVPLAYER_LIVE_EMBY_NAME 指定源名，默认取第一个 Emby 源。

    #[test]
    #[ignore = "network: needs a configured Emby source and cargo test -- --ignored"]
    fn live_records_probe_resume() {
        let home = std::env::var("HOME").expect("HOME");
        let settings = std::fs::read_to_string(format!(
            "{home}/Library/Application Support/DvPlayer/settings.json"
        ))
        .expect("读不到 settings.json");
        let value: serde_json::Value = serde_json::from_str(&settings).unwrap();
        let wanted = std::env::var("DVPLAYER_LIVE_EMBY_NAME").ok();
        let source = value["sources"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|s| s["kind"] == "emby")
            .find(|s| {
                wanted
                    .as_deref()
                    .map_or(true, |name| s["name"].as_str() == Some(name))
            })
            .expect("settings 里没有可用的 Emby 源")
            .clone();

        let mut emby = EmbySource::new(
            source["id"].as_str().unwrap_or("live-probe").to_string(),
            "live".into(),
            "Emby".into(),
            source["base"].as_str().unwrap_or_default().to_string(),
            source["username"].as_str().unwrap_or_default().to_string(),
            source["password"].as_str().unwrap_or_default().to_string(),
            source["proxy"].as_str().unwrap_or_default().to_string(),
        );
        println!("探测目标：{}（{}）", emby.name, emby.base);
        emby.login().expect("登录失败");

        // 0. 服务器版本（免鉴权）。
        match emby.get::<serde_json::Value>("/System/Info/Public", &[]) {
            Ok(info) => println!(
                "服务器：{}，版本 {}",
                info["ServerName"].as_str().unwrap_or("?"),
                info["Version"].as_str().unwrap_or("?")
            ),
            Err(err) => println!("服务器版本查询失败：{err}"),
        }

        let user = emby.user_id().expect("user id").to_string();

        // 1. 裸 Resume（不带任何参数）。
        probe_step(
            &emby,
            "裸 Resume",
            &format!("/Users/{user}/Items/Resume"),
            &[],
        );

        // 2. 客户端实际发的 Resume 请求（与 records() 同参数）。
        let resume_query = vec![
            ("MediaTypes", "Video".to_string()),
            ("Limit", "30".to_string()),
            ("Fields", LIST_FIELDS.to_string()),
            ("EnableImages", "true".to_string()),
            ("ImageTypeLimit", "2".to_string()),
            ("EnableImageTypes", "Primary,Backdrop".to_string()),
        ];
        probe_step(
            &emby,
            "客户端 Resume 请求",
            &format!("/Users/{user}/Items/Resume"),
            &resume_query,
        );

        // 3. 端到端：records() 必须能拿到带续播点的条目。
        let started = std::time::Instant::now();
        match emby.records() {
            Ok(records) => {
                println!(
                    "records() 端到端：{:?} 返回 {} 条",
                    started.elapsed(),
                    records.len()
                );
                for record in records.iter().take(10) {
                    println!(
                        "  - {}（{}/{}s）{}",
                        record.title, record.position_seconds, record.duration_seconds, record.item_id
                    );
                }
            }
            Err(err) => println!("records() 失败：{err}"),
        }

        // 4. records() / list() 的真实解析路径诊断：Resume 响应按
        //    ItemQueryDto 解析，打印错误原文与首条字段类型（定位 null 形态）。
        probe_parse_and_dump(
            &emby,
            "Resume 响应",
            &format!("/Users/{user}/Items/Resume"),
            &resume_query,
        );

        // 5. 普通库列表（浏览路径）解析诊断：核实是否同样带显式 null 字段。
        probe_parse_and_dump(
            &emby,
            "库列表响应",
            &format!("/Users/{user}/Items"),
            &[
                ("Recursive", "true".to_string()),
                ("Limit", "3".to_string()),
                ("Fields", LIST_FIELDS.to_string()),
                ("EnableUserData", "true".to_string()),
            ],
        );
    }

    /// 抓原始响应并按 ItemQueryDto（records() / list() 的真实路径）解析，
    /// 打印解析结果；再打印首条各字段的 JSON 类型，定位 null 形态。
    fn probe_parse_and_dump(emby: &EmbySource, label: &str, path: &str, query: &[(&str, String)]) {
        let raw: serde_json::Value = match emby.get(path, query) {
            Ok(value) => value,
            Err(err) => {
                println!("[{label}] 抓取失败：{err}");
                return;
            }
        };
        match serde_json::from_value::<ItemQueryDto>(raw.clone()) {
            Ok(dto) => println!("[{label}] ItemQueryDto 解析成功：{} 条", dto.items.len()),
            Err(err) => println!("[{label}] ItemQueryDto 解析失败：{err}"),
        }
        if let Some(items) = raw["Items"].as_array().and_then(|items| items.first()) {
            let Some(obj) = items.as_object() else {
                println!("  首条不是对象");
                return;
            };
            let mut keys: Vec<&String> = obj.keys().collect();
            keys.sort();
            println!("  首条字段（键: 类型 预览）：");
            for key in keys {
                let value = &obj[key];
                let (kind, preview) = match value {
                    serde_json::Value::Null => ("null", "null".to_string()),
                    serde_json::Value::Bool(flag) => ("bool", flag.to_string()),
                    serde_json::Value::Number(number) => ("number", number.to_string()),
                    serde_json::Value::String(text) => {
                        let head: String = text.chars().take(40).collect();
                        ("string", format!("\"{head}\""))
                    }
                    serde_json::Value::Array(list) => ("array", format!("[{} 项]", list.len())),
                    serde_json::Value::Object(map) => ("object", format!("{{{} 键}}", map.len())),
                };
                println!("    {key}: {kind} {preview}");
            }
        }
    }

    /// 发一条探测请求并打印耗时与响应条目的非敏感元数据（串行，由调用方控制顺序）。
    fn probe_step(emby: &EmbySource, label: &str, path: &str, query: &[(&str, String)]) {
        let started = std::time::Instant::now();
        match emby.get::<serde_json::Value>(path, query) {
            Ok(value) => {
                let Some(items) = value["Items"].as_array() else {
                    println!("[{label}] 200（{:?}）：响应没有 Items 数组", started.elapsed());
                    return;
                };
                println!(
                    "[{label}] 200（{:?}）：{} 条，TotalRecordCount={}",
                    started.elapsed(),
                    items.len(),
                    value["TotalRecordCount"]
                );
                for item in items.iter().take(8) {
                    let user_data = &item["UserData"];
                    let runtime = item
                        .get("RunTimeTicks")
                        .map(|v| v.to_string())
                        .unwrap_or_else(|| "<无字段>".to_string());
                    let position = user_data["PlaybackPositionTicks"]
                        .as_i64()
                        .map(|ticks| ticks.to_string())
                        .unwrap_or_else(|| "<无>".to_string());
                    println!(
                        "  - {} [{}] id={} RunTimeTicks={} UserData={} pos={} lastPlayed={}",
                        item["Name"].as_str().unwrap_or("?"),
                        item["Type"].as_str().unwrap_or("?"),
                        item["Id"].as_str().unwrap_or("?"),
                        runtime,
                        if user_data.is_null() { "无" } else { "有" },
                        position,
                        user_data["LastPlayedDate"].as_str().unwrap_or("<无>"),
                    );
                }
                if items.len() > 8 {
                    println!("  …（其余 {} 条省略）", items.len() - 8);
                }
            }
            Err(err) => println!("[{label}] 失败（{:?}）：{err}", started.elapsed()),
        }
    }

    // —— media_bundle：详情 + PlaybackInfo 只发一轮 ——

    fn bundle_source(address: &std::net::SocketAddr) -> EmbySource {
        let mut src = source();
        src.base = format!("http://{address}");
        src.user_id = Some("user-1".into());
        src.auth.set("test-key".into());
        src
    }

    #[test]
    fn media_bundle_shares_one_detail_roundtrip() {
        let item = serde_json::json!({
            "Id": "m1",
            "Name": "某电影",
            "Type": "Movie",
            "RunTimeTicks": 72000000000i64
        })
        .to_string();
        let playback = serde_json::json!({
            "MediaSources": [{
                "Id": "s1",
                "Name": "1080p",
                "Container": "mkv",
                "RunTimeTicks": 72000000000i64,
                "MediaStreams": [
                    { "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 },
                    { "Type": "Audio", "Codec": "aac", "Channels": 2 }
                ]
            }]
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", item), ("200 OK", playback)]);
        let src = bundle_source(&address);

        let bundle = crate::sources::MediaSource::media_bundle(&src, "m1").unwrap();
        let requests = wait_requests(rx);

        assert_eq!(requests.len(), 2, "详情 + PlaybackInfo 只应各请求一次");
        assert!(
            requests[0].starts_with("GET /Users/") && requests[0].contains("/Items/m1?"),
            "详情请求路径异常：{}",
            requests[0]
        );
        assert!(requests[1].starts_with("POST /Items/m1/PlaybackInfo"));
        let info = bundle.info.expect("应返回媒体信息");
        assert_eq!(info.video.and_then(|v| v.height), Some(1080));
        let play = bundle.play.expect("应返回播放源");
        assert!(play.url.contains("/Videos/m1/stream"));
    }

    #[test]
    fn media_bundle_keeps_info_when_playback_info_fails() {
        let item = serde_json::json!({
            "Id": "m1",
            "Name": "某电影",
            "Type": "Movie"
        })
        .to_string();
        let (address, rx) = mock_server(vec![
            ("200 OK", item),
            ("500 Internal Server Error", "{\"Error\":\"boom\"}".into()),
        ]);
        let src = bundle_source(&address);

        let bundle = crate::sources::MediaSource::media_bundle(&src, "m1").unwrap();
        let requests = wait_requests(rx);

        assert_eq!(requests.len(), 2);
        assert!(bundle.info.is_some(), "PlaybackInfo 失败时仍应返回详情媒体信息");
        assert!(bundle.play.is_none(), "PlaybackInfo 失败时没有播放源");
    }

    #[test]
    fn media_bundle_reuses_item_media_sources_without_playback_info() {
        let item = serde_json::json!({
            "Id": "m1",
            "Name": "某电影",
            "Type": "Movie",
            "RunTimeTicks": 72000000000i64,
            "MediaSources": [{
                "Id": "s1",
                "Name": "1080p",
                "Container": "mkv",
                "RunTimeTicks": 72000000000i64,
                "MediaStreams": [
                    { "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 },
                    { "Type": "Audio", "Codec": "aac", "Channels": 2 }
                ]
            }]
        })
        .to_string();
        let (address, rx) = mock_server(vec![("200 OK", item)]);
        let src = bundle_source(&address);

        let bundle = crate::sources::MediaSource::media_bundle(&src, "m1").unwrap();
        let requests = wait_requests(rx);

        assert_eq!(requests.len(), 1, "条目详情已带 MediaSources，不应再请求 PlaybackInfo");
        assert!(bundle.info.is_some());
        let play = bundle.play.expect("应返回播放源");
        assert!(play.url.contains("MediaSourceId=s1"));
    }

    #[test]
    fn media_bundle_returns_empty_bundle_when_detail_fails() {
        let (address, rx) = mock_server(vec![
            ("500 Internal Server Error", "{\"Error\":\"boom\"}".into()),
        ]);
        let src = bundle_source(&address);

        let bundle = crate::sources::MediaSource::media_bundle(&src, "m1").unwrap();
        let requests = wait_requests(rx);

        assert_eq!(requests.len(), 1, "详情失败后不应再发 PlaybackInfo");
        assert!(bundle.info.is_none());
        assert!(bundle.play.is_none());
    }
}
