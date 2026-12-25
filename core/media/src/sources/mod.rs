//! 媒体源适配器。
//!
//! 每个服务器（飞牛、Emby、Jellyfin…）实现 [`MediaSource`]，对外只暴露一套模型
//! （见 `crate::models`）。上层的界面、播放器、聚合逻辑都只认这套模型，
//! 换服务器不用改界面。

pub mod emby;
pub mod fnos;
pub mod jellyfin;
pub mod local;
pub mod plex;
/// 凭据自愈：鉴权类 401 后重登一次并重试（单飞收敛，见模块文档）。
pub(crate) mod auth;
/// 版本 / 分段路由：条目 id 后追加不透明选择器（见模块文档）。
pub(crate) mod routing;

pub use emby::EmbySource;
pub use fnos::FnOsSource;
pub use jellyfin::JellyfinSource;
pub use local::LocalSource;

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::error::{MediaError, Result};
use crate::models::{
    Genre, ImageSource, ListQuery, MediaDetail, MediaInfo, MediaItem, MediaLibrary, Paged,
    Person, PlayRecord, PlaySource,
};

/// 外挂字幕下载地址里的扩展名。文本字幕按编码给：`ass` / `ssa` 保留样式，
/// 其余文本统一 `srt`（服务器会转码）；图形字幕区分 PGS 和 VobSub。
pub(crate) fn subtitle_extension(codec: &str, is_bitmap: bool) -> &'static str {
    let codec = codec.to_ascii_lowercase();
    match codec.as_str() {
        "hdmv_pgs_subtitle" | "pgssub" | "pgs" => "sup",
        "dvd_subtitle" | "dvdsub" | "vobsub" => "sub",
        "ass" | "ssa" => "ass",
        "webvtt" | "vtt" => "vtt",
        _ if is_bitmap => "sup",
        _ => "srt",
    }
}

/// 一个媒体源的连接参数。序列化后就是 `dv_source_create` 的入参。
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceConfig {
    pub id: String,
    pub name: String,
    /// 适配器类型，见 [`SUPPORTED_KINDS`]。
    pub kind: String,
    pub base: String,
    #[serde(default)]
    pub username: String,
    #[serde(default)]
    pub password: String,
    /// 本地源的进度 / 缓存放这里（两端传 Application Support 目录）。
    #[serde(default)]
    pub data_dir: String,
    /// 本地源的多个根目录。为空时退回 `base`，老配置不用迁移。
    /// 单目录仍写 `base`，`paths` 只在用户加了第二个目录时才填。
    #[serde(default)]
    pub paths: Vec<String>,
    /// 网络服务器的 HTTP 代理，例如 `http://127.0.0.1:7890`；空表示直连。
    /// 这个源的接口、海报下载和播放请求都走它。
    #[serde(default)]
    pub proxy: String,
    /// 网络服务器的备用线路。`base` 是当前使用的那条，这里按顺序放其它地址；
    /// 连不上时自动往下试，老配置为空就只用 `base`。
    #[serde(default)]
    pub lines: Vec<String>,
    /// STRM 库是否允许联网刮削（TMDB）。默认关；只影响手动刮削。
    #[serde(default)]
    pub online_scrape: bool,
    /// 线路的自定义显示名，键是配置里原样的 URL。
    ///
    /// 以 URL 为键而不是与 `lines` 并列的数组：切线路会把选中的 URL 从 `lines`
    /// 挪到 `base`、自动换线也会重排顺序，数组下标会错位；URL 不会。老配置
    /// 没有这个字段时按空表处理，旧核心读到新字段也会忽略（serde 默认）。
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub line_names: BTreeMap<String, String>,
    /// 网盘凭据的不透明 JSON。只由三端从安全存储读出后注入，不写普通配置。
    /// 核心的 `Debug` 会脱敏，日志里看不到 Cookie。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub credential: String,
    /// 登录后拿到的账号显示名；卡片副标题用，非机密。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub account: String,
    /// 网盘根目录 id（默认 `0`）。高级项，正常界面不显示。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub root_id: String,
}

impl std::fmt::Debug for SourceConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SourceConfig")
            .field("id", &self.id)
            .field("name", &self.name)
            .field("kind", &self.kind)
            .field("base", &self.base)
            .field("username", &self.username)
            .field("data_dir", &self.data_dir)
            .field("paths", &self.paths)
            .field("proxy", &self.proxy)
            .field("lines", &self.lines)
            .field("line_names", &self.line_names)
            .field("credential", &self.credential.is_empty().then_some("<redacted>"))
            .field("account", &self.account)
            .field("root_id", &self.root_id)
            .finish()
    }
}

impl SourceConfig {
    /// 依次尝试的线路：`base` 在前，其余按配置顺序，去空去重。
    ///
    /// 只有走 HTTP 的服务器支持多线路；本地目录和 SMB / NFS / WebDAV 挂载
    /// 永远只用 `base`，路径不能被当成线路去连。
    pub fn line_candidates(&self) -> Vec<String> {
        if !matches!(self.kind.as_str(), "fnos" | "feiniu" | "emby" | "jellyfin" | "plex") {
            return vec![self.base.clone()];
        }

        let mut out = Vec::new();
        let base = self.base.trim();
        if !base.is_empty() {
            out.push(base.to_string());
        }
        for line in &self.lines {
            let line = line.trim();
            if !line.is_empty() && !out.iter().any(|seen| seen == line) {
                out.push(line.to_string());
            }
        }
        // 老配置地址为空时保持原样交给适配器报错，别悄悄变成「没有地址」。
        if out.is_empty() {
            out.push(self.base.clone());
        }
        out
    }
}

/// 当前实现的适配器类型。界面的「添加源」下拉框直接用它。
pub const SUPPORTED_KINDS: &[&str] = &[
    "fnos", "emby", "jellyfin", "local", "strm", "plex", "p115", "quark", "custom",
];

/// 媒体源的最小接口。
///
/// 约定：
/// - `login` 负责拿到并保存凭据（token / session key），其它方法都假定已登录；
/// - 所有方法都可能被 UI 线程池并发调用，实现必须是 `Send + Sync`；
/// - 失败用 [`MediaError`](crate::error::MediaError)，不要 panic。
pub trait MediaSource: Send + Sync {
    /// 适配器类型，和 [`SourceConfig::kind`] 一致。
    fn kind(&self) -> &'static str;

    /// 用户在界面上看到的名称。
    fn name(&self) -> &str;

    fn login(&mut self) -> Result<()>;

    fn libraries(&self) -> Result<Vec<MediaLibrary>>;

    /// 媒体库第一层条目。`query` 带筛选与排序，默认值等于「全部、服务器默认顺序」。
    fn items(
        &self,
        library_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>>;

    /// 某个条目下的子条目（剧集 → 季 → 集）。
    fn children(
        &self,
        parent_id: &str,
        page: i32,
        page_size: i32,
        query: &ListQuery,
    ) -> Result<Paged<MediaItem>>;

    /// 这个库里可用的风格列表。没有概念的源返回空。
    fn genres(&self, _scope_id: &str) -> Result<Vec<Genre>> {
        Ok(Vec::new())
    }

    /// 关键词搜索。返回的是平铺的条目（可能是集/文件），由上层按父级归并。
    fn search(&self, query: &str) -> Result<Vec<MediaItem>>;

    /// 限定一个已有库；不支持时不能退回全源查询。
    fn search_library(
        &self,
        _library_id: &str,
        _query: &str,
        _page: i32,
        _page_size: i32,
        _options: &ListQuery,
    ) -> Result<Paged<MediaItem>> {
        Err(MediaError::Other("此来源不支持按库搜索".into()))
    }

    /// 网盘索引查询，不调用远程文件搜索或播放解析。
    fn indexed_items(&self, _query: &str, _libraries: &[i64], _offset: usize, _limit: usize) -> Result<Vec<MediaItem>> {
        Err(MediaError::Other("此来源没有本地媒体索引".into()))
    }

    /// 同一条目下可单独选择的版本；没有独立版本时沿用原始条目。
    fn versions(&self, _item_id: &str) -> Result<Vec<crate::models::ItemSource>> {
        Ok(Vec::new())
    }

    /// 收藏 / 取消收藏。不支持这个概念的源返回错误。
    fn set_favorite(&self, _item_id: &str, _favorite: bool) -> Result<()> {
        Err(MediaError::Other("这个服务器不支持收藏".into()))
    }

    /// 收藏列表。没有收藏概念的源返回空页。
    fn favorites(&self, page: i32, page_size: i32) -> Result<Paged<MediaItem>> {
        Ok(Paged::empty(page, page_size))
    }

    /// 标记已观看 / 未观看。
    fn set_watched(&self, _item_id: &str, _watched: bool) -> Result<()> {
        Err(MediaError::Other("这个服务器不支持标记观看状态".into()))
    }

    /// 移除观看记录（从「继续观看」里清掉，不影响已看标记）。
    fn remove_play_record(&self, _item_id: &str) -> Result<()> {
        Err(MediaError::Other("这个服务器不支持移除观看记录".into()))
    }

    /// 条目详情：背景图、简介、季集数等列表接口没有的信息。
    fn detail(&self, item_id: &str) -> Result<MediaDetail>;

    /// 继续观看列表，按最近播放排序。
    fn records(&self) -> Result<Vec<PlayRecord>>;

    /// 直播频道节目单。没有直播/节目单能力的来源返回错误。
    fn live_programmes(&self, _channel_id: &str, _refresh: bool) -> Result<Vec<crate::models::LiveProgramme>> {
        Err(MediaError::Other("这个来源不支持直播节目单".into()))
    }

    /// 上报进度（秒）。
    fn report_progress(&self, item_id: &str, position: i64, duration: i64) -> Result<()>;

    /// 播放结束 / 关窗时上报一次。Emby 这类服务端只有在 `Stopped` 时才把
    /// 位置写进 UserData；默认实现退化成普通进度上报，不影响其他源。
    fn report_stopped(&self, item_id: &str, position: i64, duration: i64) -> Result<()> {
        self.report_progress(item_id, position, duration)
    }

    /// 取播放源：直链、请求头、续播点、轨道。
    fn play_source(&self, item_id: &str) -> Result<PlaySource>;

    /// 手动刮削要处理的条目（id / 名称 / 本地路径）。
    ///
    /// 默认没有：网盘和服务器源需要界面把「当前已加载」的条目传进来，
    /// 不能由核心重新扫描。本地 / STRM 库直接给扫描结果。
    fn scrape_inputs(&self) -> Vec<crate::scrape::ScrapeInput> {
        Vec::new()
    }

    /// 某个演职员参与过的作品。
    fn person_works(&self, _person_id: &str) -> Result<Vec<MediaItem>> {
        Ok(Vec::new())
    }

    /// 演职人员（演员 / 导演 / 编剧）。没有这个概念就返回空列表。
    fn people(&self, _item_id: &str) -> Result<Vec<Person>> {
        Ok(Vec::new())
    }

    /// 库统计：电影 / 剧集数量。拿不到就返回错误，卡片整行不显示。
    ///
    /// 这是轻量接口，实现方应只发一两个请求并设置比普通列表更短的超时；
    /// 默认实现表示「这个源没有统计」。
    fn counts(&self) -> Result<crate::stats::SourceCounts> {
        Err(MediaError::Other("这个服务器没有库统计".into()))
    }

    /// 详情页「媒体信息」：编码、分辨率、比特率、音轨明细。
    ///
    /// 拿不到就返回错误，界面把这一块整段藏起来——宁可没有，也不要一排空行。
    fn media_info(&self, _item_id: &str) -> Result<MediaInfo> {
        Err(MediaError::Other("这个服务器不支持媒体信息".into()))
    }

    /// 详情页一次取全：媒体信息 + 播放源。
    ///
    /// 默认实现并行各调一次；飞牛两者读的是同一对 `/play/info` + `/stream`，
    /// 由适配器里的 `play_payload` 短缓存 + 单飞合成一轮。
    fn media_bundle(&self, item_id: &str) -> Result<crate::models::MediaBundle> {
        // 两次取数互不依赖：并行发出去（界面以前就是 `async let` / `Task.WhenAll`），
        // 串行会让 Emby / Jellyfin 首次进详情多等一轮。
        // 两边各自失败都不该拖垮另一边：界面本来就把它们当两份可选数据用。
        let (info, play) = std::thread::scope(|scope| {
            let info = scope.spawn(|| self.media_info(item_id).ok());
            let play = self.play_source(item_id).ok();
            (info.join().unwrap_or(None), play)
        });

        Ok(crate::models::MediaBundle { info, play })
    }

    /// 取图片地址与鉴权头。
    fn image_source(&self, path: &str) -> Result<ImageSource>;

    /// 按显示宽度取图（像素）。飞牛拼 `?w=`，Emby / Jellyfin 换 `maxWidth`；
    /// 默认忽略宽度（本地源直接读文件）。`0` 表示按用途取默认尺寸。
    fn image_source_sized(&self, path: &str, _width: u32) -> Result<ImageSource> {
        self.image_source(path)
    }

    /// 自定义源 v2 的首页栏目。普通源没有这个概念，默认返回 None，调用方不因此报错。
    fn home_feed(&self) -> Result<Option<crate::models::HomeFeed>> {
        Ok(None)
    }

    /// 自定义源 v2 的动态筛选定义；键与选项值由源协议定义，普通源默认返回 None。
    fn filter_definitions(&self) -> Result<Option<Vec<crate::models::FilterDefinition>>> {
        Ok(None)
    }

    /// 带浏览范围和已选条件的筛选定义。普通源没有动态筛选，默认复用旧入口。
    fn filter_definitions_scoped(
        &self,
        _scope_id: Option<&str>,
        _query: &ListQuery,
    ) -> Result<Option<Vec<crate::models::FilterDefinition>>> {
        self.filter_definitions()
    }
}

/// 按 `kind` 造一个适配器。新增服务器时只在这里加一个分支。
pub fn create(config: &SourceConfig) -> Option<Box<dyn MediaSource>> {
    let kind = config.kind.trim().to_ascii_lowercase();
    match kind.as_str() {
        "fnos" | "feiniu" => Some(Box::new(FnOsSource::new(
            config.id.clone(),
            config.name.clone(),
            config.base.clone(),
            config.username.clone(),
            config.password.clone(),
            config.proxy.clone(),
        ))),
        "emby" => Some(Box::new(EmbySource::new(
            config.id.clone(),
            config.name.clone(),
            "Emby".to_string(),
            config.base.clone(),
            config.username.clone(),
            config.password.clone(),
            config.proxy.clone(),
        ))),
        "jellyfin" => Some(Box::new(JellyfinSource::new(
            config.id.clone(),
            config.name.clone(),
            config.base.clone(),
            config.username.clone(),
            config.password.clone(),
            config.proxy.clone(),
        ))),
        "plex" => Some(Box::new(plex::mapping::create(config))),
        "p115" | "quark" => crate::cloud::source::create(config),
        "custom" => Some(Box::new(crate::custom::CustomSource::new(config))),
        "local" | "folder" => {
            let roots = if config.paths.is_empty() {
                vec![config.base.clone()]
            } else {
                config.paths.clone()
            };
            Some(Box::new(LocalSource::new_with_roots(
                config.id.clone(),
                config.name.clone(),
                roots,
                config.data_dir.clone(),
            )))
        }
        "strm" => {
            let roots = if config.paths.is_empty() {
                vec![config.base.clone()]
            } else {
                config.paths.clone()
            };
            Some(Box::new(LocalSource::new_strm(
                config.id.clone(),
                config.name.clone(),
                roots,
                config.data_dir.clone(),
            )))
        }
        _ => None,
    }
}

/// 运行时注入的客户端标识（设备名 / 应用版本），见 [set_client_info]。
///
/// 各端共用同一份核心库（Android 手机 / TV 尤其如此），编译期分不出「是哪个 App」，
/// 应用版本只有 App 自己知道，所以走运行时注入而不是构建期写死。
static CLIENT_INFO: std::sync::OnceLock<ClientInfo> = std::sync::OnceLock::new();

struct ClientInfo {
    device: String,
    version: String,
}

/// 各端启动时调一次（建媒体源之前）：把「设备名 / 应用版本」交给核心，
/// Emby / Jellyfin 的认证头和服务端面板都照它显示。
///
/// 空串表示该项用编译期兜底（[client_device] / [client_version]）。
/// 只认第一次调用：启动时设一次，之后不再改。
pub fn set_client_info(device: &str, version: &str) {
    let _ = CLIENT_INFO.set(ClientInfo {
        device: device.to_string(),
        version: version.to_string(),
    });
}

/// Emby / Jellyfin 客户端标识里的设备名：运行时注入优先，
/// 没注入按编译目标平台推导。
///
/// 以前写死 `Windows`，Android 和 macOS 连上去，服务端面板里也全显示成 Windows。
pub(crate) fn client_device() -> &'static str {
    if let Some(info) = CLIENT_INFO.get() {
        if !info.device.is_empty() {
            return &info.device;
        }
    }
    if cfg!(target_os = "android") {
        "Android"
    } else if cfg!(target_os = "macos") {
        "macOS"
    } else if cfg!(target_os = "windows") {
        "Windows"
    } else if cfg!(target_os = "ios") {
        "iOS"
    } else {
        "Linux"
    }
}

/// 客户端标识里的版本：运行时注入的应用版本优先，没注入退回共享核心版本。
///
/// 以前写死 `0.1.0`，和服务端面板对不上任何一端的安装包。
pub(crate) fn client_version() -> &'static str {
    if let Some(info) = CLIENT_INFO.get() {
        if !info.version.is_empty() {
            return &info.version;
        }
    }
    env!("CARGO_PKG_VERSION")
}

/// 显示名是否只是占位：空、产品名（Emby / Jellyfin）、旧版表单默认值。
///
/// 各端都有一份对应的判断，口径必须一致；否则会出现「核心已经换上服务器真名，
/// 界面却认为用户取过名而丢弃」，表现为清空名称后拿不回真名。
pub fn is_placeholder_name(name: &str, label: &str) -> bool {
    let name = name.trim();
    // 「飞牛影视」是 Windows / macOS 旧表单的默认名：从飞牛类型改成 Emby / Jellyfin
    // 时会被带过来，那不是用户取的名字。
    name.is_empty()
        || name == "服务器"
        || name == "飞牛影视"
        || name.eq_ignore_ascii_case(label)
}

/// 统一构造 HTTP 客户端：设了代理的服务器，接口请求全走代理。
pub(crate) fn http_client(proxy: &str) -> reqwest::blocking::Client {
    http_client_builder(proxy)
        .build()
        .unwrap_or_else(|_| reqwest::blocking::Client::new())
}

/// 登录和鉴权 API 只跟随同源重定向。
///
/// reqwest 不会清理 X-Emby-Token 等自定义头，307/308 还会重发登录密码。
/// 因此必须在发送下一跳之前拦截，而不能等收到响应再检查 host。
/// 码流探测仍用 http_client，保留它已有的 CDN 跳转行为。
pub(crate) fn authenticated_http_client(proxy: &str) -> reqwest::blocking::Client {
    http_client_builder(proxy)
        .redirect(same_origin_redirect_policy())
        .build()
        // 和 Client::new 一样，TLS 初始化失败不能创建客户端；这里尤其不能
        // 回退到默认的、不限制跨源重定向的客户端。
        .expect("无法初始化媒体服务器 HTTP 客户端")
}

fn same_origin_redirect_policy() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        let same_origin = attempt.previous().first().is_some_and(|initial| {
            initial.scheme() == attempt.url().scheme()
                && initial.host_str() == attempt.url().host_str()
                && initial.port_or_known_default() == attempt.url().port_or_known_default()
        });
        if !same_origin {
            return attempt.error("已阻止跨源 API 重定向，请填写服务器最终地址");
        }
        // custom 策略不会自动限制重定向次数，继续沿用 reqwest 的 10 跳上限。
        reqwest::redirect::Policy::limited(10).redirect(attempt)
    })
}

fn http_client_builder(proxy: &str) -> reqwest::blocking::ClientBuilder {
    let mut builder = reqwest::blocking::Client::builder()
        .timeout(std::time::Duration::from_secs(30))
        // 多线路自动切换时，对端不回包不能让每条线路各等满 30 秒。
        .connect_timeout(std::time::Duration::from_secs(8))
        // reqwest 默认**不发** User-Agent 头，而 Emby（及其前的反代 / 防护）
        // 把空 UA 的请求直接挡在登录校验之前：403 EMPTY_OR_AMBIGUOUS_USER_AGENT。
        // 统一带一个带版本的身份头，服务端面板里也认得出是哪一端。
        .user_agent(format!("DVPlayer/{}", client_version()));
    if let Some(proxy) = normalize_proxy(proxy) {
        match reqwest::Proxy::all(&proxy) {
            Ok(configured) => builder = builder.proxy(configured),
            Err(err) => {
                // 代理写错不拦着直连：至少还能用，设置页会照原样存着。
                eprintln!("代理地址无效，已忽略：{proxy}（{err}）");
            }
        }
    }

    builder
}

/// 把 `reqwest::Error` 的 source 链展开。
///
/// `Display` 只有一句 “error sending request for url”，到底是 DNS、拒绝连接还是
/// 证书错误全被藏住了；排查网络问题只看这一句等于没看。
pub(crate) fn http_error(err: reqwest::Error) -> MediaError {
    use std::error::Error as _;
    let mut text = err.to_string();
    let mut source = err.source();
    while let Some(cause) = source {
        text.push_str(" <- ");
        text.push_str(&cause.to_string());
        source = cause.source();
    }
    MediaError::Other(format!("http error: {text}"))
}

/// 确认响应真的来自服务器本身，而不是被网络准入系统劫持到了认证页。
///
/// 公共 WiFi、校园网、宿舍网会把未认证客户端的 HTTP 请求 307 到自己的登录页，
/// reqwest 自动跟随之后，调用方拿到的是一段 HTML（或连接失败），用户只能看到
/// 「error sending request」这种没法自救的提示。这里比较最终 URL 的 host：
/// 和配置里的服务器不一样，就说明请求根本没到服务器。
pub(crate) fn ensure_same_host(response: &reqwest::blocking::Response, base: &str) -> Result<()> {
    let Ok(base_url) = reqwest::Url::parse(base) else {
        return Ok(());
    };
    let Some(expected) = base_url.host_str() else {
        return Ok(());
    };
    let actual = response.url().host_str().unwrap_or_default();
    if !actual.eq_ignore_ascii_case(expected) {
        return Err(MediaError::Other(format!(
            "网络需要网页认证：请求被跳转到 {actual}。先用浏览器打开任意网站登录一次，再重试"
        )));
    }
    Ok(())
}

/// 代理地址允许只写 `127.0.0.1:7890`，补成 `http://`。
pub(crate) fn normalize_proxy(raw: &str) -> Option<String> {
    let value = raw.trim();
    if value.is_empty() {
        return None;
    }

    Some(if value.contains("://") {
        value.to_string()
    } else {
        format!("http://{value}")
    })
}

/// 登录失败时补上重定向信息；请求地址和状态码本身在 `connect` 日志行里。
///
/// 反代把 `http` 301 到 `https` 时，HTTP 客户端会把登录 POST 改写成 GET，
/// Emby / Jellyfin 便回 401「Invalid username or password」——
/// 表面上看就是账号填错了。把最终地址写进错误文本，日志里才能一眼分清。
pub(crate) fn login_error_context(
    label: &str,
    requested: &str,
    final_url: &str,
    status: u16,
    err: MediaError,
) -> MediaError {
    let note = redirect_note(requested, final_url);

    match err {
        // 401 的 Display 已经带状态码（`api error 401: …`），只在重定向时追加提示，
        // 普通失败保持原来的短文案，界面上的错误行不会被 URL 撑长。
        MediaError::Api { code, msg } => MediaError::Api {
            code,
            msg: format!("{msg}{note}"),
        },
        MediaError::Other(msg) => {
            MediaError::Other(format!("{label} 登录失败（HTTP {status}）：{msg}{note}"))
        }
        other => MediaError::Other(format!(
            "{label} 登录失败（HTTP {status}）：{other}{note}"
        )),
    }
}

/// 请求被重定向时给一句可操作的提示；没重定向就是空串。
pub(crate) fn redirect_note(requested: &str, final_url: &str) -> String {
    if final_url == requested {
        return String::new();
    }

    format!("；请求被重定向到 {final_url}，POST 可能被改成了 GET（地址如果是 http，试试 https）")
}

/// 取响应头的 Content-Type MIME（去掉 `; charset=…` 这类参数）。
/// 没有该头、或头值不是合法 UTF-8 时返回 None。
pub(crate) fn response_content_type(response: &reqwest::blocking::Response) -> Option<String> {
    let raw = response
        .headers()
        .get(reqwest::header::CONTENT_TYPE)?
        .to_str()
        .ok()?;
    let mime = raw.split(';').next()?.trim();
    (!mime.is_empty()).then(|| mime.to_string())
}

/// 登录响应 JSON 解析失败时，说明「服务器到底回了什么」：Content-Type 与体字节数；
/// 回的是网页时再追加一句可操作的提示。
///
/// 只作提示、不作拒绝：有反代会给 JSON 接口错标 text/html，解析成不成功只看体本身，
/// Content-Type 不影响成功路径。调用方把这条 note 排在响应体摘录**之前**——
/// FFI 出口对错误文本限长 200 字符，排最后的摘录先被截断，诊断信息才不会被吃掉。
pub(crate) fn login_parse_failure_note(content_type: Option<&str>, body: &str) -> String {
    let mut note = match content_type {
        Some(ct) => format!("响应为 {ct}（{} 字节）", body.len()),
        None => format!("响应无 Content-Type（{} 字节）", body.len()),
    };
    if matches!(content_type, Some(ct) if ct.starts_with("text/html")) {
        note.push_str("；服务器返回的是网页：地址可能指向反代面板/登录页/防护页，请核对地址、端口与 /emby 前缀");
    }
    note
}

/// Emby / Jellyfin 的 `DateCreated`（ISO 8601）→ unix 秒。
///
/// 形如 `2024-05-01T12:34:56.0000000Z` 或 `2024-05-01T20:34:56+08:00`；
/// 小数秒忽略，时区换成 UTC。日期不合法返回 None（界面就不显示，不猜）。
pub(crate) fn iso8601_to_unix(raw: &str) -> Option<i64> {
    let s = raw.trim();
    let (date, rest) = s.split_once('T').or_else(|| s.split_once(' '))?;

    let mut parts = date.split('-');
    let year: i64 = parts.next()?.parse().ok()?;
    let month: i64 = parts.next()?.parse().ok()?;
    let day: i64 = parts.next()?.parse().ok()?;
    if parts.next().is_some() || !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }

    // 时区：`Z` / `+08:00` / `-0500`；没有就按 UTC。
    let (time, offset) = if let Some(t) = rest.strip_suffix('Z').or_else(|| rest.strip_suffix('z')) {
        (t, 0)
    } else if let Some(idx) = rest.rfind('+').or_else(|| rest.rfind('-')) {
        let (t, zone) = rest.split_at(idx);
        let sign: i64 = if zone.starts_with('-') { -1 } else { 1 };
        let digits: String = zone.chars().filter(|c| c.is_ascii_digit()).collect();
        if digits.len() != 4 {
            return None;
        }
        let hours: i64 = digits[..2].parse().ok()?;
        let minutes: i64 = digits[2..].parse().ok()?;
        (t, sign * (hours * 3600 + minutes * 60))
    } else {
        (rest, 0)
    };

    let mut hms = time.split(':');
    let hour: i64 = hms.next()?.parse().ok()?;
    let minute: i64 = hms.next()?.parse().ok()?;
    let second: i64 = hms.next()?.split('.').next()?.parse().ok()?;
    if !(0..=23).contains(&hour) || !(0..=59).contains(&minute) || !(0..=60).contains(&second) {
        return None;
    }

    Some(
        days_from_civil(year, month, day) * 86_400 + hour * 3600 + minute * 60 + second
            - offset,
    )
}

/// 公历日期 → 1970-01-01 起的天数（Howard Hinnant 的算法，不引 chrono）。
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = if month > 2 { month - 3 } else { month + 9 };
    let doy = (153 * mp + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

// —— 条目标签的中文化 ——
//
// 服务器给的是英文职位和 ISO 639 语言代码，界面统一显示中文；
// 认不出来的原样返回，别把有用信息吞掉。

/// `Actor` / `Director` … → 演员 / 导演 / 编剧。
pub(crate) fn job_label(raw: &str) -> Option<String> {
    let value = raw.trim();
    if value.is_empty() {
        return None;
    }

    let label = match value.to_ascii_lowercase().as_str() {
        "actor" | "actress" | "cast" => "演员",
        "director" | "directing" => "导演",
        "writer" | "screenplay" | "writing" => "编剧",
        "producer" | "production" => "制片",
        "gueststar" => "客串",
        "composer" | "sound" => "音乐",
        "editor" | "editing" => "剪辑",
        "camera" | "cinematography" => "摄影",
        _ => return Some(value.to_string()),
    };

    Some(label.into())
}

/// `chi` / `eng` / `jpn` … → 中文 / 英语 / 日语；`und` / `zz-unknown` 视为没识别出来。
pub(crate) fn language_label(raw: &str) -> Option<String> {
    let value = raw.trim();
    if value.is_empty() {
        return None;
    }

    let lower = value.to_ascii_lowercase();
    // `zz` 是 ISO 639 的保留码，飞牛的 `zz-unknown` 跟 `und` 一样是「不知道」。
    if lower.starts_with("zz")
        || matches!(lower.as_str(), "und" | "unknown" | "unk" | "undetermined" | "mul" | "zxx" | "mis")
    {
        return None;
    }

    let label = match lower.as_str() {
        "chi" | "zho" | "zh" | "chs" | "cht" | "yue" | "cmn" => "中文",
        "eng" | "en" => "英语",
        "jpn" | "ja" => "日语",
        "kor" | "ko" => "韩语",
        "fra" | "fre" | "fr" => "法语",
        "deu" | "ger" | "de" => "德语",
        "spa" | "es" => "西班牙语",
        "rus" | "ru" => "俄语",
        "ita" | "it" => "意大利语",
        "por" | "pt" => "葡萄牙语",
        "tha" | "th" => "泰语",
        "hin" | "hi" => "印地语",
        "ara" | "ar" => "阿拉伯语",
        _ => return Some(value.to_string()),
    };

    Some(label.into())
}

// —— ffprobe 风格字段的宽松读取 ——
//
// 各家服务器的流信息字段名和类型都不统一（`bit_rate` 有时是数字有时是字符串，
// 帧率有 `frame_rate` / `avg_frame_rate` 两种写法），这里按候选键名挨个试，
// 类型对不上就跳过，交给界面显示「没有这一项」。

/// 取第一个非空的字符串字段；数字转成字符串。
pub(crate) fn pick_str(v: &serde_json::Value, keys: &[&str]) -> Option<String> {
    keys.iter().filter_map(|k| v.get(*k)).find_map(|value| match value {
        serde_json::Value::String(s) => {
            let trimmed = s.trim();
            if trimmed.is_empty() || trimmed == "0" {
                None
            } else {
                Some(trimmed.to_string())
            }
        }
        serde_json::Value::Number(n) => Some(n.to_string()),
        _ => None,
    })
}

pub(crate) fn pick_i64(v: &serde_json::Value, keys: &[&str]) -> Option<i64> {
    keys.iter().filter_map(|k| v.get(*k)).find_map(|value| match value {
        serde_json::Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        serde_json::Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    })
}

pub(crate) fn pick_i32(v: &serde_json::Value, keys: &[&str]) -> Option<i32> {
    pick_i64(v, keys).and_then(|n| i32::try_from(n).ok()).filter(|n| *n > 0)
}

pub(crate) fn pick_f64(v: &serde_json::Value, keys: &[&str]) -> Option<f64> {
    keys.iter().filter_map(|k| v.get(*k)).find_map(|value| match value {
        serde_json::Value::Number(n) => n.as_f64(),
        serde_json::Value::String(s) => parse_rate(s),
        _ => None,
    })
}

/// `"30000/1001"`、`"29.97"` 都能认。
pub(crate) fn parse_rate(raw: &str) -> Option<f64> {
    let raw = raw.trim();
    // 飞牛写成 `"30 fps"`，Emby 是纯数字。
    let raw = raw
        .strip_suffix("fps")
        .or_else(|| raw.strip_suffix("FPS"))
        .unwrap_or(raw)
        .trim();
    if raw.is_empty() || raw == "0" || raw == "0/0" {
        return None;
    }

    match raw.split_once('/') {
        Some((num, den)) => {
            let num: f64 = num.trim().parse().ok()?;
            let den: f64 = den.trim().parse().ok()?;
            (den != 0.0).then_some(num / den)
        }
        None => raw.parse().ok(),
    }
}

pub(crate) fn pick_bool(v: &serde_json::Value, keys: &[&str]) -> Option<bool> {
    keys.iter().filter_map(|k| v.get(*k)).find_map(|value| match value {
        serde_json::Value::Bool(b) => Some(*b),
        serde_json::Value::Number(n) => Some(n.as_i64().unwrap_or(0) != 0),
        serde_json::Value::String(s) => match s.trim().to_ascii_lowercase().as_str() {
            "" => None,
            "0" | "false" | "no" | "progressive" => Some(false),
            _ => Some(true),
        },
        _ => None,
    })
}

#[cfg(test)]
mod line_tests {
    use super::*;

    fn config(kind: &str, base: &str, lines: &[&str]) -> SourceConfig {
        SourceConfig {
            id: "s1".into(),
            name: "源".into(),
            kind: kind.into(),
            base: base.into(),
            username: String::new(),
            password: String::new(),
            data_dir: String::new(),
            paths: Vec::new(),
            proxy: String::new(),
            online_scrape: false,
            lines: lines.iter().map(|line| line.to_string()).collect(),
            line_names: Default::default(),
            ..SourceConfig::default()
        }
    }

    #[test]
    fn cloud_kinds_are_registered_and_old_configs_still_decode() {
        assert!(SUPPORTED_KINDS.contains(&"p115"));
        assert!(SUPPORTED_KINDS.contains(&"quark"));

        // 老配置没有 credential / account / rootId：serde 默认值必须补上。
        let config: SourceConfig = serde_json::from_str(
            r#"{"id":"s1","name":"115","kind":"p115","base":""}"#,
        )
        .unwrap();
        assert!(config.credential.is_empty());
        assert!(config.account.is_empty());
        assert!(config.root_id.is_empty());

        // 注册了就要能造出适配器；没登录时 login 给出可操作的错误，而不是 panic。
        let mut source = create(&config).expect("p115 应该已注册");
        let error = source.login().unwrap_err().to_string();
        assert!(error.contains("登录"), "实际错误：{error}");
    }

    #[test]
    fn line_candidates_put_base_first_and_drop_duplicates() {
        let cfg = config(
            "fnos",
            " http://a:1 ",
            &["http://b:2", " http://a:1 ", "", " http://b:2 "],
        );
        assert_eq!(
            cfg.line_candidates(),
            vec![
                "http://a:1".to_string(),
                "http://b:2".to_string()
            ]
        );
    }

    #[test]
    fn line_candidates_are_ignored_for_non_http_sources() {
        let cfg = config("local", "/media", &["/other"]);
        assert_eq!(cfg.line_candidates(), vec!["/media".to_string()]);
    }

    #[test]
    fn language_label_drops_unknown_codes() {
        // 飞牛给的是 `zz-unknown`，和 `und` 一样不该显示给用户。
        assert_eq!(language_label("zz-unknown"), None);
        assert_eq!(language_label("zz"), None);
        assert_eq!(language_label("und"), None);
        assert_eq!(language_label("unknown"), None);
        assert_eq!(language_label(""), None);
    }

    #[test]
    fn language_label_maps_known_codes() {
        assert_eq!(language_label("chi").as_deref(), Some("中文"));
        assert_eq!(language_label("yue").as_deref(), Some("中文"));
        assert_eq!(language_label("eng").as_deref(), Some("英语"));
        assert_eq!(language_label("CMN").as_deref(), Some("中文"));
    }

    #[test]
    fn iso8601_dates_to_unix() {
        // Emby / Jellyfin 的 DateCreated：UTC、带偏移两种写法都要认。
        assert_eq!(
            iso8601_to_unix("2024-05-01T00:00:00.0000000Z"),
            Some(1_714_521_600)
        );
        assert_eq!(
            iso8601_to_unix("2024-05-01T08:00:00.0000000+08:00"),
            Some(1_714_521_600)
        );
        assert_eq!(iso8601_to_unix("2024-05-01T00:00:00"), Some(1_714_521_600));
        assert_eq!(iso8601_to_unix(""), None);
        assert_eq!(iso8601_to_unix("2024-13-01T00:00:00Z"), None);
    }
}

#[cfg(test)]
mod proxy_tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::{TcpListener, TcpStream};

    fn read_http_request(socket: &mut TcpStream) -> String {
        socket
            .set_read_timeout(Some(std::time::Duration::from_secs(2)))
            .unwrap();
        let mut request = Vec::new();
        let mut buf = [0; 1024];
        loop {
            let n = socket.read(&mut buf).unwrap();
            assert_ne!(n, 0, "请求没有发送完整");
            request.extend_from_slice(&buf[..n]);
            if let Some(end) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                let headers = String::from_utf8_lossy(&request[..end]);
                let content_length = headers.lines().find_map(|line| {
                    let (name, value) = line.split_once(':')?;
                    name.eq_ignore_ascii_case("content-length")
                        .then(|| value.trim().parse::<usize>().unwrap())
                }).unwrap_or(0);
                if request.len() >= end + 4 + content_length {
                    return String::from_utf8(request).unwrap();
                }
            }
        }
    }

    #[test]
    fn authenticated_client_rejects_cross_port_redirects_before_sending_credentials() {
        for status in [302, 307, 308] {
            let destination = TcpListener::bind("127.0.0.1:0").unwrap();
            destination.set_nonblocking(true).unwrap();
            let location = format!("http://{}/capture", destination.local_addr().unwrap());
            let (stop, stopped) = std::sync::mpsc::channel();
            let capture = std::thread::spawn(move || loop {
                match destination.accept() {
                    Ok((mut socket, _)) => {
                        let request = read_http_request(&mut socket);
                        socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
                        return Some(request);
                    }
                    Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                        match stopped.recv_timeout(std::time::Duration::from_millis(10)) {
                            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
                            _ => return None,
                        }
                    }
                    Err(err) => panic!("读取重定向请求失败：{err}"),
                }
            });
            let origin = TcpListener::bind("127.0.0.1:0").unwrap();
            let url = format!("http://{}/login", origin.local_addr().unwrap());
            let server = std::thread::spawn(move || {
                let (mut socket, _) = origin.accept().unwrap();
                let request = read_http_request(&mut socket);
                write!(socket,
                    "HTTP/1.1 {status} Redirect\r\nLocation: {location}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                ).unwrap();
                request
            });

            let result = authenticated_http_client("")
                .post(url)
                .header("X-Emby-Token", "test-token")
                .header("X-Emby-Authorization", "test-auth")
                .body(r#"{"Pw":"test-password"}"#)
                .timeout(std::time::Duration::from_secs(2))
                .send();

            let request = server.join().unwrap();
            assert!(request.contains("test-password"));
            let _ = stop.send(());
            let captured = capture.join().unwrap();
            assert!(captured.is_none(),
                "跨端口目标已收到凭据，HTTP {status}: {captured:?}");
            let error = result.unwrap_err();
            assert!(error.is_redirect(), "HTTP {status}");
            assert!(http_error(error).to_string().contains("请填写服务器最终地址"));
        }
    }

    #[test]
    fn authenticated_client_rejects_host_and_scheme_changes() {
        for destination_host in ["http://localhost", "https://127.0.0.1"] {
            let origin = TcpListener::bind("127.0.0.1:0").unwrap();
            let port = origin.local_addr().unwrap().port();
            let destination = origin.try_clone().unwrap();
            let server = std::thread::spawn(move || {
                let (mut socket, _) = origin.accept().unwrap();
                read_http_request(&mut socket);
                write!(socket,
                    "HTTP/1.1 307 Redirect\r\nLocation: {destination_host}:{port}/capture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                ).unwrap();
            });

            let result = authenticated_http_client("")
                .post(format!("http://127.0.0.1:{port}/login"))
                .body("test-password")
                .timeout(std::time::Duration::from_secs(2))
                .send();

            server.join().unwrap();
            assert!(result.unwrap_err().is_redirect(), "{destination_host}");
            destination.set_nonblocking(true).unwrap();
            assert!(matches!(destination.accept(), Err(err)
                if err.kind() == std::io::ErrorKind::WouldBlock));
        }
    }

    #[test]
    fn authenticated_client_preserves_same_origin_redirects() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/login", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let (mut first, _) = listener.accept().unwrap();
            read_http_request(&mut first);
            first.write_all(b"HTTP/1.1 307 Redirect\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
            drop(first);
            let (mut second, _) = listener.accept().unwrap();
            let request = read_http_request(&mut second);
            second.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
            request
        });

        let response = authenticated_http_client("")
            .post(url)
            .header("X-Emby-Token", "test-token")
            .body("test-password")
            .timeout(std::time::Duration::from_secs(2))
            .send().unwrap();

        let request = server.join().unwrap();
        assert_eq!(response.status(), reqwest::StatusCode::OK);
        assert!(request.starts_with("POST /final "));
        assert!(request.to_ascii_lowercase().contains("x-emby-token: test-token"));
        assert!(request.ends_with("test-password"));
    }

    #[test]
    fn normalizes_proxy_address() {
        assert_eq!(normalize_proxy(""), None);
        assert_eq!(normalize_proxy("   "), None);
        assert_eq!(
            normalize_proxy("127.0.0.1:7890").as_deref(),
            Some("http://127.0.0.1:7890")
        );
        assert_eq!(
            normalize_proxy("http://10.0.0.2:8080").as_deref(),
            Some("http://10.0.0.2:8080")
        );
    }

    #[test]
    fn login_redirect_note_only_when_url_changed() {
        assert!(redirect_note("http://h/login", "http://h/login").is_empty());

        let note = redirect_note("http://h/login", "https://h/login");
        assert!(note.contains("https://h/login"), "缺少最终地址：{note}");
        assert!(note.contains("https"), "缺少 https 提示：{note}");
    }

    #[test]
    fn http_client_sends_requests_through_proxy() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket
                .set_read_timeout(Some(std::time::Duration::from_secs(10)))
                .unwrap();
            let mut buf = [0u8; 2048];
            let n = socket.read(&mut buf).unwrap();
            let text = String::from_utf8_lossy(&buf[..n]).to_string();
            let _ = socket.write_all(
                b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            );
            text
        });

        let client = http_client(&format!("127.0.0.1:{port}"));
        let _ = client.get("http://media.invalid/probe").send();

        let request = handle.join().unwrap();
        assert!(
            request.starts_with("GET http://media.invalid/probe "),
            "代理没有收到绝对地址请求：{request}"
        );
    }

    /// Emby（及其前的反代 / 防护）把空 User-Agent 的请求挡在登录校验之前：
    /// 403 EMPTY_OR_AMBIGUOUS_USER_AGENT，而 reqwest 默认不发 UA 头。
    /// 锁住共享客户端一定带身份 UA，别再让整源 403。
    #[test]
    fn http_client_sends_user_agent() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket
                .set_read_timeout(Some(std::time::Duration::from_secs(10)))
                .unwrap();
            let mut buf = [0u8; 2048];
            let n = socket.read(&mut buf).unwrap();
            let _ = socket.write_all(
                b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            );
            String::from_utf8_lossy(&buf[..n]).to_lowercase()
        });

        let client = http_client("");
        let _ = client
            .get(format!("http://127.0.0.1:{port}/probe"))
            .send();

        let request = handle.join().unwrap();
        assert!(
            request.contains("user-agent: dvplayer/"),
            "请求没带 User-Agent：{request}"
        );
    }

    /// 起一个只回一次固定响应的 mock 服务器，返回它的地址与服务线程句柄。
    fn serve_response_once(response: Vec<u8>) -> (String, std::thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            read_http_request(&mut socket);
            socket.write_all(&response).unwrap();
            socket.flush().unwrap();
        });
        (format!("http://{addr}"), handle)
    }

    fn http_response(content_type: &str, body: &[u8]) -> Vec<u8> {
        let mut out = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            body.len()
        )
        .into_bytes();
        out.extend_from_slice(body);
        out
    }

    fn http_response_encoded(content_type: &str, encoding: &str, body: &[u8]) -> Vec<u8> {
        let mut out = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {content_type}\r\nContent-Encoding: {encoding}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            body.len()
        )
        .into_bytes();
        out.extend_from_slice(body);
        out
    }

    fn emby_config(base: &str) -> SourceConfig {
        SourceConfig {
            id: "s1".into(),
            name: "测试源".into(),
            kind: "emby".into(),
            base: base.into(),
            username: "tester".into(),
            password: "secret".into(),
            ..SourceConfig::default()
        }
    }

    #[test]
    fn parse_failure_note_names_html_response() {
        let note = login_parse_failure_note(Some("text/html"), "<html>…</html>");
        assert!(note.contains("text/html"), "缺 Content-Type：{note}");
        assert!(note.contains(&format!("{} 字节", "<html>…</html>".len())), "缺体长度：{note}");
        assert!(note.contains("服务器返回的是网页"), "缺网页提示：{note}");
        assert!(note.contains("/emby"), "缺地址核对提示：{note}");
    }

    #[test]
    fn parse_failure_note_json_content_type_has_no_page_hint() {
        let note = login_parse_failure_note(Some("application/json"), "Error processing request.");
        assert!(note.contains("application/json"), "缺 Content-Type：{note}");
        assert!(note.contains(&format!("{} 字节", "Error processing request.".len())), "缺体长度：{note}");
        assert!(!note.contains("服务器返回的是网页"), "非网页响应不该带网页提示：{note}");
    }

    #[test]
    fn parse_failure_note_without_content_type() {
        let note = login_parse_failure_note(None, "");
        assert!(note.contains("响应无 Content-Type"), "实际：{note}");
        assert!(note.contains("0 字节"), "实际：{note}");
        assert!(!note.contains("服务器返回的是网页"), "实际：{note}");
    }

    /// 解析失败 + text/html：报错带 Content-Type、体长度与网页提示，
    /// 且这些关键信息在 FFI 出口 200 字符限长后仍然完整（截断安全）。
    #[test]
    fn emby_login_html_response_error_is_actionable() {
        let body = b"<!DOCTYPE html><html><body>reverse proxy panel</body></html>";
        let (base, server) = serve_response_once(http_response("text/html; charset=utf-8", body));
        let mut source = create(&emby_config(&base)).expect("emby 源应能创建");
        let error = source.login().unwrap_err().to_string();
        server.join().unwrap();

        assert!(error.contains("登录返回无法解析"), "报错基线格式变了：{error}");
        assert!(error.contains("text/html"), "缺 Content-Type：{error}");
        assert!(error.contains(&format!("{} 字节", body.len())), "缺体长度：{error}");
        assert!(error.contains("服务器返回的是网页"), "缺网页提示：{error}");

        // 截断安全：FFI 出口清洗（限长 200）后关键信息仍在，先被截的只能是尾部摘录。
        let sanitized = crate::error::sanitize_error_text(&error);
        assert!(sanitized.contains("text/html"), "清洗后缺 Content-Type：{sanitized}");
        assert!(sanitized.contains("服务器返回的是网页"), "清洗后缺网页提示：{sanitized}");
    }

    /// Content-Type 是 application/json 但体不是 JSON：报错带 CT，不带网页提示。
    #[test]
    fn emby_login_json_content_type_non_json_body() {
        let body = b"Error processing request.";
        let (base, server) = serve_response_once(http_response("application/json", body));
        let mut source = create(&emby_config(&base)).expect("emby 源应能创建");
        let error = source.login().unwrap_err().to_string();
        server.join().unwrap();

        assert!(error.contains("application/json"), "缺 Content-Type：{error}");
        assert!(error.contains(&format!("{} 字节", body.len())), "缺体长度：{error}");
        assert!(!error.contains("服务器返回的是网页"), "非网页响应不该带网页提示：{error}");
    }

    /// 红线：Content-Type 只作提示不作拒绝。反代把 JSON 接口错标 text/html 时，
    /// 体是合法 JSON 就照常登录成功，成功路径与 Content-Type 无关。
    #[test]
    fn emby_login_success_ignores_content_type() {
        let body = br#"{"AccessToken":"tok123","User":{"Id":"user1","Name":"tester"}}"#;
        let (base, server) = serve_response_once(http_response("text/html", body));
        let mut source = create(&emby_config(&base)).expect("emby 源应能创建");
        source.login().expect("体是合法 JSON 就应照常成功，与 Content-Type 无关");
        server.join().unwrap();
    }

    /// 部分反代可能无视 Accept-Encoding 直接回 brotli，
    /// reqwest 开齐解压特性后要透明解压，不能把压缩字节当 JSON 解析。
    #[test]
    fn emby_login_decodes_brotli_response() {
        // {"AccessToken":"tok123","User":{"Id":"user1","Name":"tester"}} 的 Brotli 编码。
        let compressed: &[u8] = &[
            139, 30, 128, 123, 34, 65, 99, 99, 101, 115, 115, 84, 111, 107, 101, 110, 34, 58, 34,
            116, 111, 107, 49, 50, 51, 34, 44, 34, 85, 115, 101, 114, 34, 58, 123, 34, 73, 100,
            34, 58, 34, 117, 115, 101, 114, 49, 34, 44, 34, 78, 97, 109, 101, 34, 58, 34, 116,
            101, 115, 116, 101, 114, 34, 125, 125, 3,
        ];
        let response = http_response_encoded("application/json", "br", compressed);
        let (base, server) = serve_response_once(response);
        let mut source = create(&emby_config(&base)).expect("emby 源应能创建");
        source.login().expect("br 压缩的登录响应应透明解压");
        server.join().unwrap();
    }
}
