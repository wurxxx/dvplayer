using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Threading;
using Microsoft.Win32.SafeHandles;

namespace DvPlayer.Services;

/// <summary>
/// 共享核心（Rust）的 C ABI 绑定。所有业务逻辑在 core/media 里，
/// 这里只做 JSON ↔ 强类型对象的转换。
/// </summary>
public sealed partial class MediaCore : IDisposable
{
    private const string Lib = "dvplayer_media";

    private static readonly JsonSerializerOptions Json = new()
    {
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    /// <summary>
    /// Hub 句柄。用 SafeHandle 而不是裸 IntPtr：P/Invoke 期间运行时会加引用，
    /// Dispose 会等在途调用返回后才 dv_hub_free，避免「重连时释放、页面还在调」的释放后使用。
    /// 已释放后再调用会抛 ObjectDisposedException，而不是把野指针交给原生侧。
    /// </summary>
    private readonly HubHandle _handle;

    /// <summary>进程内单调递增的实例编号：每次 <see cref="Create"/> 一个号。</summary>
    private static int _instanceCounter;

    /// <summary>
    /// 实例标识：图片 / 拼贴缓存作用域拿它区分新旧核心的图——重连 / 换源
    /// 会新建实例，旧核心的图不能再复用。跨进程也稳定（都从 1 起），
    /// 磁盘缓存键含作用域，重启后同一配置仍命中同一份文件。
    /// </summary>
    public int InstanceId { get; }

    private MediaCore(HubHandle handle)
    {
        _handle = handle;
        InstanceId = Interlocked.Increment(ref _instanceCounter);
    }

    public bool IsValid => !_handle.IsInvalid && !_handle.IsClosed;

    public static string Version()
    {
        try
        {
            // ReadEnvelope 内部已经 dv_string_free，这里不能再释放一次（会堆损坏）。
            return ReadEnvelope<string>(dv_version()) ?? "unknown";
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return "unavailable: " + ex.Message;
        }
    }

    /// <summary>
    /// 注入客户端标识（设备名 / 应用版本）：启动时调一次，见 Rust <c>dv_set_client_info</c>。
    /// 空串表示该项用编译期兜底；核心没加载时不拦着启动。
    /// </summary>
    public static void SetClientInfo(string device, string version)
    {
        try
        {
            dv_set_client_info(device, version);
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
        }
    }

    // —— Plex 网页登录 ——
    //
    // Plex 没有「用户名 + 密码」接口：授权只能在 Plex 官方页面完成。核心持有
    // PIN 流程，这里只把「浏览器地址 → 轮询 → 服务器列表」转成强类型对象。

    /// <summary>开始一次 Plex 网页登录，返回会话 id 与浏览器地址。</summary>
    public static ApiResult<PlexLoginStartDto> PlexLoginStart(string deviceName)
    {
        try
        {
            var config = JsonSerializer.Serialize(new { deviceName }, Json);
            return ReadPlex<PlexLoginStartDto>(dv_plex_login_start(config));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<PlexLoginStartDto>.Fail(ex.Message);
        }
    }

    /// <summary>轮询一次登录状态；<c>Phase == "authorized"</c> 时 <c>Servers</c> 可写进源配置。</summary>
    public static ApiResult<PlexLoginPollDto> PlexLoginPoll(string session)
    {
        try
        {
            return ReadPlex<PlexLoginPollDto>(dv_plex_login_poll(session));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<PlexLoginPollDto>.Fail(ex.Message);
        }
    }

    // —— 网盘扫码登录 ——
    //
    // 115 / 夸克没有账号密码接口：核心持有二维码矩阵与 Cookie 兑换，这里只转发。

    /// <summary>开始网盘登录；cookie 非空时直接校验并返回 authorized。</summary>
    public static ApiResult<CloudLoginStartDto> CloudLoginStart(
        string kind, string app = "", string cookie = "", string proxy = "")
    {
        try
        {
            var payload = JsonSerializer.Serialize(new { kind, app, cookie, proxy }, Json);
            return ReadPlex<CloudLoginStartDto>(dv_cloud_login_start(payload));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<CloudLoginStartDto>.Fail(ex.Message);
        }
    }

    /// <summary>轮询一次扫码状态；authorized 时凭据只出现这一次。</summary>
    public static ApiResult<CloudLoginPollDto> CloudLoginPoll(string session)
    {
        try
        {
            return ReadPlex<CloudLoginPollDto>(dv_cloud_login_poll(session));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<CloudLoginPollDto>.Fail(ex.Message);
        }
    }

    /// <summary>取消登录会话，幂等。</summary>
    public static void CloudLoginCancel(string session)
    {
        try
        {
            if (string.IsNullOrEmpty(session))
            {
                return;
            }
            var ptr = dv_cloud_login_cancel(session);
            if (ptr != IntPtr.Zero)
            {
                dv_string_free(ptr);
            }
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
        }
    }

    /// <summary>放弃登录会话（关掉窗口时调）。幂等，失败也不影响界面。</summary>
    public static void PlexLoginCancel(string session)
    {
        try
        {
            var ptr = dv_plex_login_cancel(session);
            if (ptr != IntPtr.Zero)
            {
                dv_string_free(ptr);
            }
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
        }
    }

    // —— 线路（多地址） ——
    //
    // 线路类型 / 协议 / 主机 / 端口 / 测速都在共享核心（core/media/src/lines.rs）
    // 里算，这里只转发。Inspect 不联网；Probe 发一次请求，最长 ~4s。

    /// <summary>一个源的全部线路（类型 / 地址 / 当前），不联网。</summary>
    public static ApiResult<LineInfoListDto> InspectLines(SourceConfig source)
    {
        try
        {
            var json = JsonSerializer.Serialize(source, Json);
            return ReadPlex<LineInfoListDto>(dv_lines_inspect(json));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<LineInfoListDto>.Fail(ex.Message);
        }
    }

    /// <summary>逐条测速：可达性、延迟、最快线路。阻塞调用，调用方放后台线程。</summary>
    public static ApiResult<LineProbeReportDto> ProbeLines(SourceConfig source, int timeoutMs = 4000)
    {
        try
        {
            var json = JsonSerializer.Serialize(source, Json);
            return ReadPlex<LineProbeReportDto>(dv_lines_probe(json, timeoutMs));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<LineProbeReportDto>.Fail(ex.Message);
        }
    }

    /// <summary>读上次缓存的库统计（电影 / 剧集数量），不联网。</summary>
    public static ApiResult<SourceCountsDto> CachedSourceCounts(SourceConfig source, string cacheDir)
    {
        try
        {
            var json = JsonSerializer.Serialize(source, Json);
            return ReadPlex<SourceCountsDto>(dv_source_counts_cached(json, cacheDir));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<SourceCountsDto>.Fail(ex.Message);
        }
    }

    /// <summary>
    /// 刷新库统计并写缓存。缓存还新鲜（maxAgeMs &gt; 0）时核心直接回缓存，
    /// 不联网。阻塞调用，调用方放后台线程。
    /// </summary>
    public static ApiResult<SourceCountsDto> SourceCounts(
        SourceConfig source, string cacheDir, long maxAgeMs = 600_000)
    {
        try
        {
            var json = JsonSerializer.Serialize(source, Json);
            return ReadPlex<SourceCountsDto>(dv_source_counts(json, cacheDir, maxAgeMs));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return ApiResult<SourceCountsDto>.Fail(ex.Message);
        }
    }

    /// <summary>
    /// 刷新库统计，优先复用 hub 里该源已登录的实例：部分服务端对同 DeviceId
    /// 重新登录会轮换 token 并立即作废旧 token，另起实例刷新统计会把浏览在用
    /// 的 token 顶掉（见 Rust <c>dv_hub_source_counts</c>）。hub 不可用时退回
    /// <see cref="SourceCounts"/> 的新建登录路径。阻塞调用，调用方放后台线程。
    /// </summary>
    public ApiResult<SourceCountsDto> HubSourceCounts(
        SourceConfig source, string cacheDir, long maxAgeMs = 600_000)
    {
        if (!IsValid)
        {
            return SourceCounts(source, cacheDir, maxAgeMs);
        }

        try
        {
            var json = JsonSerializer.Serialize(source, Json);
            return ReadPlex<SourceCountsDto>(dv_hub_source_counts(_handle, json, cacheDir, maxAgeMs));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException or ObjectDisposedException)
        {
            return ApiResult<SourceCountsDto>.Fail(ex.Message);
        }
    }

    /// <summary>
    /// 读 Plex 登录返回的 JSON 外壳。这三条接口的错误里带机器可读的 code，
    /// 界面要按 code 区分「等授权」和「失败」，所以不走忽略错误的 ReadEnvelope。
    /// </summary>
    private static ApiResult<T> ReadPlex<T>(IntPtr ptr)
    {
        if (ptr == IntPtr.Zero)
        {
            return ApiResult<T>.Fail("native call returned null");
        }

        try
        {
            var text = Marshal.PtrToStringUTF8(ptr);
            if (string.IsNullOrEmpty(text))
            {
                return ApiResult<T>.Fail("empty native response");
            }

            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            var ok = root.TryGetProperty("ok", out var okProp) && okProp.ValueKind == JsonValueKind.True;
            if (!ok)
            {
                var error = root.TryGetProperty("error", out var e) ? e.GetString() : "unknown error";
                var code = root.TryGetProperty("code", out var c) ? c.GetString() : null;
                var errorCode = root.TryGetProperty("errorCode", out var ec) && ec.ValueKind == JsonValueKind.String
                    ? ec.GetString()
                    : null;
                var retryable = root.TryGetProperty("retryable", out var r) && r.ValueKind == JsonValueKind.True;
                return ApiResult<T>.Fail(
                    string.IsNullOrEmpty(code) ? error ?? "unknown error" : $"{code}: {error}",
                    errorCode ?? code,
                    retryable);
            }

            if (!root.TryGetProperty("data", out var data) || data.ValueKind == JsonValueKind.Null)
            {
                return ApiResult<T>.Fail("missing data");
            }

            return ApiResult<T>.Success(data.Deserialize<T>(Json)!);
        }
        catch (JsonException ex)
        {
            return ApiResult<T>.Fail("bad json: " + ex.Message);
        }
        finally
        {
            dv_string_free(ptr);
        }
    }

    /// <summary>新建一个空聚合句柄；随后用 <see cref="Add"/> 逐个接源。</summary>
    public static MediaCore? Create()
    {
        try
        {
            var handle = dv_hub_new();
            return handle == IntPtr.Zero ? null : new MediaCore(new HubHandle(handle));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            throw new MediaCoreMissingException(ex);
        }
    }

    /// <summary>添加并登录一个源。单个源失败不影响已连上的源。</summary>
    public ApiResult<SourceInfoDto> Add(SourceConfig config)
    {
        var json = JsonSerializer.Serialize(config, Json);
        var ptr = dv_hub_add(_handle, json);
        return Read(ptr, root => root.Deserialize<SourceInfoDto>(Json)!);
    }

    /// <summary>
    /// 并行建连多个源：核心给每个源开一个线程去登录，全部完成后按入参顺序返回。
    /// 单次调用顶掉以前的逐个 Add，3 个服务器不用再等 3 份时间。
    /// </summary>
    public ApiResult<List<SourceConnectDto>> AddMany(IReadOnlyList<SourceConfig> configs)
    {
        var json = JsonSerializer.Serialize(configs, Json);
        var ptr = dv_hub_add_many(_handle, json);
        return Read(ptr, root => root.Deserialize<List<SourceConnectDto>>(Json) ?? new());
    }

    /// <summary>
    /// 并行建连多个源，`onEach` 在每个源刚连完时立即回调（哪个先完成哪个先到，
    /// 回调来自建连线程）。返回值仍是全部完成后的完整结果。
    /// </summary>
    public ApiResult<List<SourceConnectDto>> AddManyStream(
        IReadOnlyList<SourceConfig> configs, Action<SourceConnectDto> onEach)
    {
        var json = JsonSerializer.Serialize(configs, Json);
        void OnConnect(IntPtr ptr, IntPtr userData)
        {
            if (ptr == IntPtr.Zero)
            {
                return;
            }

            var text = Marshal.PtrToStringUTF8(ptr);
            if (string.IsNullOrEmpty(text))
            {
                return;
            }

            try
            {
                var dto = JsonSerializer.Deserialize<SourceConnectDto>(text, Json);
                if (dto is not null)
                {
                    onEach(dto);
                }
            }
            catch (JsonException)
            {
                // 单个源的回报格式不对不该拖垮其它源。
            }
        }

        ConnectCallback callback = OnConnect;
        var pinned = GCHandle.Alloc(callback);
        try
        {
            var ptr = dv_hub_add_many_stream(
                _handle, json, callback, GCHandle.ToIntPtr(pinned));
            return Read(ptr, root => root.Deserialize<List<SourceConnectDto>>(Json) ?? new());
        }
        finally
        {
            pinned.Free();
        }
    }

    /// <summary>已连上的源（设置页显示状态用）。</summary>
    public ApiResult<List<SourceInfoDto>> Sources()
    {
        var ptr = dv_hub_sources(_handle);
        return Read(ptr, root => root.Deserialize<List<SourceInfoDto>>(Json) ?? new());
    }

    public ApiResult<List<MediaLibraryDto>> SourceLibraries(string sourceId)
    {
        var ptr = dv_hub_source_libraries(_handle, sourceId);
        return Read(ptr, root => root.Deserialize<List<MediaLibraryDto>>(Json) ?? new());
    }

    public ApiResult<List<MediaLibraryDto>> Libraries()
    {
        var ptr = dv_hub_libraries(_handle);
        return Read(ptr, root => root.Deserialize<List<MediaLibraryDto>>(Json) ?? new());
    }

    /// <summary>自定义源 v2 首页；只查询指定源，条目 ID 已带源前缀。</summary>
    public ApiResult<HomeFeedDto> CustomHome(string sourceId)
    {
        var ptr = dv_hub_custom_home(_handle, sourceId);
        return Read(ptr, root => root.Deserialize<HomeFeedDto>(Json)!);
    }

    /// <summary>自定义源 v2 动态筛选定义；没有此能力时返回失败而不是空列表。</summary>
    public ApiResult<List<FilterDefinitionDto>> CustomFilters(string sourceId)
    {
        var ptr = dv_hub_custom_filters(_handle, sourceId);
        return Read(ptr, root => root.Deserialize<List<FilterDefinitionDto>>(Json) ?? new());
    }

    /// <summary>按浏览范围和当前条件取自定义源筛选定义；scopeId 为空字符串表示不限定范围。</summary>
    public ApiResult<List<FilterDefinitionDto>> CustomFilters(
        string sourceId, string? scopeId, ListQuery? query = null)
    {
        var ptr = dv_hub_custom_filters_scoped(_handle, sourceId, scopeId ?? "", QueryJson(query));
        return Read(ptr, root => root.Deserialize<List<FilterDefinitionDto>>(Json) ?? new());
    }

    public ApiResult<PagedDto<MediaItemDto>> Items(
        string libraryId, int page, int pageSize, ListQuery? query = null)
    {
        var ptr = dv_hub_items(_handle, libraryId, page, pageSize, QueryJson(query));
        return Read(ptr, root => root.Deserialize<PagedDto<MediaItemDto>>(Json)!);
    }

    /// <summary>随机播放：库顶层条目里均匀随机挑一条可播的（目录不算）。</summary>
    public ApiResult<MediaItemDto> ShufflePick(string libraryId)
    {
        var ptr = dv_hub_shuffle_pick(_handle, libraryId);
        return Read(ptr, root => root.Deserialize<MediaItemDto>(Json)!);
    }

    public ApiResult<PagedDto<MediaItemDto>> Children(
        string parentId, int page, int pageSize, ListQuery? query = null)
    {
        var ptr = dv_hub_children(_handle, parentId, page, pageSize, QueryJson(query));
        return Read(ptr, root => root.Deserialize<PagedDto<MediaItemDto>>(Json)!);
    }

    public ApiResult<List<LiveProgrammeDto>> LiveProgrammes(string channelId, bool refresh)
    {
        var ptr = dv_hub_live_programmes(_handle, channelId, refresh ? 1 : 0);
        return Read(ptr, root => root.Deserialize<List<LiveProgrammeDto>>(Json) ?? new());
    }

    /// <summary>这个库里可用的风格（飞牛是 TMDB genre，Emby 是 Genres 名）。</summary>
    public ApiResult<List<GenreDto>> Genres(string scopeId)
    {
        var ptr = dv_hub_genres(_handle, scopeId);
        return Read(ptr, root => root.Deserialize<List<GenreDto>>(Json) ?? new());
    }

    private static string QueryJson(ListQuery? query) =>
        query is null ? "" : JsonSerializer.Serialize(query, Json);

    /// <summary>跨源关键词搜索。返回平铺的条目，集/文件由界面按父级归并。</summary>
    public ApiResult<SearchResultDto> Search(string query)
    {
        var ptr = dv_hub_search(_handle, query);
        return Read(ptr, root => root.Deserialize<SearchResultDto>(Json)
                               ?? new SearchResultDto(new List<MediaItemDto>()));
    }

    public ApiResult<List<PlayRecordDto>> Records()
    {
        var ptr = dv_hub_records(_handle);
        return Read(ptr, root => root.Deserialize<List<PlayRecordDto>>(Json) ?? new());
    }

    /// <summary>跨源收藏列表。</summary>
    public ApiResult<PagedDto<MediaItemDto>> Favorites(int page, int pageSize)
    {
        var ptr = dv_hub_favorites(_handle, page, pageSize);
        return Read(ptr, root => root.Deserialize<PagedDto<MediaItemDto>>(Json)!);
    }

    public ApiResult<bool> ReportProgress(string itemId, long position, long duration)
    {
        var ptr = dv_hub_report_progress(_handle, itemId, position, duration);
        return ReadOk(ptr);
    }

    /// <summary>播放结束 / 关窗：Emby 要这个 Stopped 才会把位置写进 UserData。</summary>
    public ApiResult<bool> ReportStopped(string itemId, long position, long duration)
    {
        var ptr = dv_hub_report_stopped(_handle, itemId, position, duration);
        return ReadOk(ptr);
    }

    /// <summary>
    /// 判定 Dolby Vision P7 是 FEL 还是 MEL：只读码流前缀（8 MB），
    /// 扫 RPU 的 <c>disable_residual_flag</c>。不需要 hub 句柄。
    /// </summary>
    public ApiResult<DoviProbeDto> ProbeDovi(
        string url, IReadOnlyList<HttpHeaderDto>? headers, string? proxy)
    {
        var headersJson = JsonSerializer.Serialize(
            (headers ?? Array.Empty<HttpHeaderDto>())
                .Select(header => new { name = header.Name, value = header.Value }),
            Json);
        var ptr = dv_probe_dovi(url, headersJson, proxy ?? "");
        return Read(ptr, root => root.Deserialize<DoviProbeDto>(Json)!);
    }

    /// <summary>收藏 / 取消收藏。</summary>
    public ApiResult<bool> SetFavorite(string itemId, bool favorite)
    {
        var ptr = dv_hub_set_favorite(_handle, itemId, favorite ? 1 : 0);
        return ReadOk(ptr);
    }

    /// <summary>标记已观看 / 未观看。</summary>
    public ApiResult<bool> SetWatched(string itemId, bool watched)
    {
        var ptr = dv_hub_set_watched(_handle, itemId, watched ? 1 : 0);
        return ReadOk(ptr);
    }

    /// <summary>移除观看记录（从「继续观看」里清掉）。</summary>
    public ApiResult<bool> RemovePlayRecord(string itemId)
    {
        var ptr = dv_hub_remove_record(_handle, itemId);
        return ReadOk(ptr);
    }

    /// <summary>条目详情：背景图、简介、季集数、播放入口。</summary>
    public ApiResult<MediaDetailDto> ItemDetail(string itemId)
    {
        var ptr = dv_hub_detail(_handle, itemId);
        return Read(ptr, root => root.Deserialize<MediaDetailDto>(Json)!);
    }

    /// <summary>取播放源：直链 + 请求头 + 续播点 + 音轨字幕。</summary>
    public ApiResult<PlaySourceDto> PlaySource(string itemId)
    {
        var ptr = dv_hub_play_source(_handle, itemId);
        return Read(ptr, root => root.Deserialize<PlaySourceDto>(Json)!);
    }

    public ApiResult<DiscoveryDto> Discover(
        string query,
        string[] sources,
        string[] libraries,
        int offset,
        int limit,
        Dictionary<string, JsonElement>? filters = null,
        string? sort = null,
        bool descending = false,
        string? cursor = null)
    {
        var payload = JsonSerializer.Serialize(new
        {
            query,
            sources,
            libraries,
            offset,
            limit,
            filters = filters ?? new Dictionary<string, JsonElement>(),
            sort,
            descending,
            cursor
        }, Json);
        return Read(dv_hub_discover(_handle, payload), root => root.Deserialize<DiscoveryDto>(Json)!);
    }

    /// <summary>
    /// 详情页一次取全：媒体信息 + 播放源。飞牛两者共用同一批请求
    /// （`/play/info` + `/stream`），Emby / Jellyfin 并行取两次，都不串行等待。
    /// </summary>
    public ApiResult<MediaBundleDto> MediaBundle(string itemId)
    {
        var ptr = dv_hub_media_bundle(_handle, itemId);
        return Read(ptr, root => root.Deserialize<MediaBundleDto>(Json)!);
    }

    /// <summary>详情页「媒体信息」：编码、分辨率、比特率、音轨明细。</summary>
    public ApiResult<MediaInfoDto> MediaInfo(string itemId)
    {
        var ptr = dv_hub_media_info(_handle, itemId);
        return Read(ptr, root => root.Deserialize<MediaInfoDto>(Json)!);
    }

    /// <summary>某个演职人员参与过的作品。</summary>
    public ApiResult<List<MediaItemDto>> PersonWorks(string personId)
    {
        var ptr = dv_hub_person_works(_handle, personId);
        return Read(ptr, root => root.Deserialize<List<MediaItemDto>>(Json) ?? new());
    }

    /// <summary>演职人员（演员 / 导演 / 编剧）。</summary>
    public ApiResult<List<PersonDto>> People(string itemId)
    {
        var ptr = dv_hub_people(_handle, itemId);
        return Read(ptr, root => root.Deserialize<List<PersonDto>>(Json) ?? new());
    }

    /// <summary>
    /// 海报地址与鉴权头（图片不能直接给 Image，要自己下载）。
    /// <paramref name="width"/> 是显示宽度（像素，0 = 按用途默认）：飞牛会在
    /// 服务端缩放到这个宽度，别再把 1MB 的原图整张拉下来。
    /// </summary>
    public ApiResult<ImageSourceDto> ImageSource(string posterPath, int width = 0)
    {
        var ptr = dv_hub_image_source_w(_handle, posterPath, width);
        return Read(ptr, root => root.Deserialize<ImageSourceDto>(Json)!);
    }

    /// <summary>只关心 ok/error 的调用（成功时没有 data）。</summary>
    private static ApiResult<bool> ReadOk(IntPtr ptr)
    {
        if (ptr == IntPtr.Zero)
        {
            return ApiResult<bool>.Fail("native call returned null");
        }

        try
        {
            var text = Marshal.PtrToStringUTF8(ptr);
            if (string.IsNullOrEmpty(text))
            {
                return ApiResult<bool>.Fail("empty native response");
            }

            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            var ok = root.TryGetProperty("ok", out var okProp) && okProp.ValueKind == JsonValueKind.True;
            if (ok)
            {
                return ApiResult<bool>.Success(true);
            }

            var error = root.TryGetProperty("error", out var e) ? e.GetString() : "unknown error";
            var errorCode = root.TryGetProperty("errorCode", out var ec) && ec.ValueKind == JsonValueKind.String
                ? ec.GetString()
                : null;
            var retryable = root.TryGetProperty("retryable", out var r) && r.ValueKind == JsonValueKind.True;
            return ApiResult<bool>.Fail(error ?? "unknown error", errorCode, retryable);
        }
        catch (JsonException ex)
        {
            return ApiResult<bool>.Fail("bad json: " + ex.Message);
        }
        finally
        {
            dv_string_free(ptr);
        }
    }

    /// <summary>统一的 JSON 解析：{ok, data, error, code}。</summary>
    private static ApiResult<T> Read<T>(IntPtr ptr, Func<JsonElement, T> map)
    {
        if (ptr == IntPtr.Zero)
        {
            return ApiResult<T>.Fail("native call returned null");
        }

        try
        {
            var text = Marshal.PtrToStringUTF8(ptr);
            if (string.IsNullOrEmpty(text))
            {
                return ApiResult<T>.Fail("empty native response");
            }

            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;

            var ok = root.TryGetProperty("ok", out var okProp) && okProp.ValueKind == JsonValueKind.True;
            if (!ok)
            {
                var error = root.TryGetProperty("error", out var e) ? e.GetString() : "unknown error";
                var errorCode = root.TryGetProperty("errorCode", out var ec) && ec.ValueKind == JsonValueKind.String
                    ? ec.GetString()
                    : null;
                var retryable = root.TryGetProperty("retryable", out var r) && r.ValueKind == JsonValueKind.True;
                return ApiResult<T>.Fail(error ?? "unknown error", errorCode, retryable);
            }

            if (!root.TryGetProperty("data", out var data) || data.ValueKind == JsonValueKind.Null)
            {
                return ApiResult<T>.Fail("missing data");
            }

            return ApiResult<T>.Success(map(data));
        }
        catch (JsonException ex)
        {
            return ApiResult<T>.Fail("bad json: " + ex.Message);
        }
        finally
        {
            dv_string_free(ptr);
        }
    }

    private static T? ReadEnvelope<T>(IntPtr ptr)
    {
        if (ptr == IntPtr.Zero)
        {
            return default;
        }

        try
        {
            var text = Marshal.PtrToStringUTF8(ptr);
            using var doc = JsonDocument.Parse(text ?? "{}");
            if (doc.RootElement.TryGetProperty("data", out var data))
            {
                return data.Deserialize<T>(Json);
            }
            return default;
        }
        catch (JsonException)
        {
            return default;
        }
        finally
        {
            dv_string_free(ptr);
        }
    }

    public void Dispose() => _handle.Dispose();

    /// <summary>
    /// dv_hub_free 只在没有在途 P/Invoke 时执行（SafeHandle 的引用计数负责）。
    /// 重复 Dispose 是安全的。
    /// </summary>
    private sealed class HubHandle : SafeHandleZeroOrMinusOneIsInvalid
    {
        public HubHandle(IntPtr handle) : base(ownsHandle: true) => SetHandle(handle);

        protected override bool ReleaseHandle()
        {
            dv_hub_free(handle);
            return true;
        }
    }

    // —— P/Invoke ——

    [DllImport(Lib, EntryPoint = "dv_hub_new", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_new();

    [DllImport(Lib, EntryPoint = "dv_hub_free", CallingConvention = CallingConvention.Cdecl)]
    private static extern void dv_hub_free(IntPtr handle);

    [DllImport(Lib, EntryPoint = "dv_hub_add", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_add(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string configJson);

    [DllImport(Lib, EntryPoint = "dv_hub_add_many", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_add_many(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string configsJson);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    private delegate void ConnectCallback(IntPtr json, IntPtr userData);

    [DllImport(Lib, EntryPoint = "dv_hub_add_many_stream", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_add_many_stream(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string configsJson,
        ConnectCallback callback,
        IntPtr userData);

    [DllImport(Lib, EntryPoint = "dv_hub_sources", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_sources(HubHandle handle);

    [DllImport(Lib, EntryPoint = "dv_set_client_info", CallingConvention = CallingConvention.Cdecl)]
    private static extern void dv_set_client_info(
        [MarshalAs(UnmanagedType.LPStr)] string device,
        [MarshalAs(UnmanagedType.LPStr)] string version);

    [DllImport(Lib, EntryPoint = "dv_string_free", CallingConvention = CallingConvention.Cdecl)]
    private static extern void dv_string_free(IntPtr text);

    [DllImport(Lib, EntryPoint = "dv_hub_source_libraries", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_source_libraries(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string sourceId);

    [DllImport(Lib, EntryPoint = "dv_hub_libraries", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_libraries(HubHandle handle);

    [DllImport(Lib, EntryPoint = "dv_hub_custom_home", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_custom_home(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string sourceId);

    [DllImport(Lib, EntryPoint = "dv_hub_custom_filters", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_custom_filters(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string sourceId);

    [DllImport(Lib, EntryPoint = "dv_hub_custom_filters_scoped", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_custom_filters_scoped(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string sourceId,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string scopeId,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string query);

    [DllImport(Lib, EntryPoint = "dv_hub_items", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_items(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string libraryId,
        int page,
        int pageSize,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string query);

    [DllImport(Lib, EntryPoint = "dv_hub_shuffle_pick", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_shuffle_pick(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string libraryId);

    [DllImport(Lib, EntryPoint = "dv_hub_children", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_children(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string parentId,
        int page,
        int pageSize,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string query);

    [DllImport(Lib, EntryPoint = "dv_hub_live_programmes", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_live_programmes(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string channelId,
        int refresh);

    [DllImport(Lib, EntryPoint = "dv_hub_genres", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_genres(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string scopeId);

    [DllImport(Lib, EntryPoint = "dv_hub_records", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_records(HubHandle handle);

    [DllImport(Lib, EntryPoint = "dv_hub_favorites", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_favorites(
        HubHandle handle,
        int page,
        int pageSize);

    [DllImport(Lib, EntryPoint = "dv_probe_dovi", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_probe_dovi(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string url,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string headersJson,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string proxy);

    [DllImport(Lib, EntryPoint = "dv_hub_report_stopped", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_report_stopped(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId,
        long position,
        long duration);

    [DllImport(Lib, EntryPoint = "dv_hub_report_progress", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_report_progress(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId,
        long position,
        long duration);

    [DllImport(Lib, EntryPoint = "dv_hub_set_favorite", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_set_favorite(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId,
        int favorite);

    [DllImport(Lib, EntryPoint = "dv_hub_set_watched", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_set_watched(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId,
        int watched);

    [DllImport(Lib, EntryPoint = "dv_hub_remove_record", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_remove_record(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_version", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_version();

    [DllImport(Lib, EntryPoint = "dv_lines_inspect", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_lines_inspect(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? config);

    [DllImport(Lib, EntryPoint = "dv_lines_probe", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_lines_probe(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? config,
        int timeoutMs);

    [DllImport(Lib, EntryPoint = "dv_source_counts_cached", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_source_counts_cached(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? config,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? cacheDir);

    [DllImport(Lib, EntryPoint = "dv_source_counts", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_source_counts(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? config,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? cacheDir,
        long maxAgeMs);

    [DllImport(Lib, EntryPoint = "dv_hub_source_counts", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_source_counts(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? config,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? cacheDir,
        long maxAgeMs);

    [DllImport(Lib, EntryPoint = "dv_plex_login_start", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_plex_login_start(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? config);

    [DllImport(Lib, EntryPoint = "dv_plex_login_poll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_plex_login_poll(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string session);

    [DllImport(Lib, EntryPoint = "dv_plex_login_cancel", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_plex_login_cancel(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string session);

    [DllImport(Lib, EntryPoint = "dv_cloud_login_start", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_cloud_login_start(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string options);

    [DllImport(Lib, EntryPoint = "dv_cloud_login_poll", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_cloud_login_poll(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string session);

    [DllImport(Lib, EntryPoint = "dv_cloud_login_cancel", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_cloud_login_cancel(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string session);

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_discover(
        HubHandle handle, [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    [DllImport(Lib, EntryPoint = "dv_hub_search", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_search(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string query);

    [DllImport(Lib, EntryPoint = "dv_hub_detail", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_detail(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_person_works", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_person_works(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string personId);

    [DllImport(Lib, EntryPoint = "dv_hub_people", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_people(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_current_versions", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_current_versions(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_item_sources", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_item_sources(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_media_info", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_media_info(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_media_bundle", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_media_bundle(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_play_source", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_play_source(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string itemId);

    [DllImport(Lib, EntryPoint = "dv_hub_image_source", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_image_source(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string posterPath);

    [DllImport(Lib, EntryPoint = "dv_hub_image_source_w", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_hub_image_source_w(
        HubHandle handle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string posterPath,
        int width);

    // —— 手动刮削 / WebDAV 同步 ——

    [DllImport(Lib, EntryPoint = "dv_sync_call", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_sync_call(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string op,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    [DllImport(Lib, EntryPoint = "dv_scrape_run", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_scrape_run(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    [DllImport(Lib, EntryPoint = "dv_scrape_source", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_scrape_source(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    [DllImport(Lib, EntryPoint = "dv_scrape_sync", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_scrape_sync(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    [DllImport(Lib, EntryPoint = "dv_progress_sync", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_progress_sync(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    /// <summary>同步核心调用；返回 `{ok,data|error}` 原文。</summary>
    public static string SyncCall(string op, string payload) =>
        TakeString(dv_sync_call(op, payload));

    public static string ScrapeRun(string payload) => TakeString(dv_scrape_run(payload));

    public static string ScrapeSource(string payload) => TakeString(dv_scrape_source(payload));

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_catalog_call(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload);

    internal static string CatalogCall(string payload) => TakeString(dv_catalog_call(payload));

    public static string ScrapeSync(string payload) => TakeString(dv_scrape_sync(payload));

    public static string ProgressSync(string payload) => TakeString(dv_progress_sync(payload));

    // —— 自定义源 ——
    //
    // dv_custom_call 返回 {ok, data|error, errorCode} 外壳；key 单独传参，不拼进
    // payload、日志或响应。所有调用都是阻塞 P/Invoke，调用方必须放后台线程。

    /// <summary>
    /// 调用自定义源入口。payload 可以是匿名对象或已序列化的 JSON 字符串；
    /// key 不进普通 JSON，只作为独立参数传给核心。
    /// </summary>
    public static CustomCallResponse CustomCall(string op, object? payload = null, string? key = null)
    {
        try
        {
            var json = payload switch
            {
                null => "{}",
                string text => text,
                _ => JsonSerializer.Serialize(payload, Json),
            };
            var cleanedKey = string.IsNullOrWhiteSpace(key) ? null : key.Trim();
            return ReadCustom(dv_custom_call(op, json, cleanedKey));
        }
        catch (Exception ex) when (ex is DllNotFoundException or BadImageFormatException or EntryPointNotFoundException)
        {
            return CustomCallResponse.Fail(ex.Message);
        }
    }

    private static CustomCallResponse ReadCustom(IntPtr ptr)
    {
        if (ptr == IntPtr.Zero)
        {
            return CustomCallResponse.Fail("native call returned null");
        }

        try
        {
            var text = Marshal.PtrToStringUTF8(ptr);
            if (string.IsNullOrEmpty(text))
            {
                return CustomCallResponse.Fail("empty native response");
            }

            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            var ok = root.TryGetProperty("ok", out var okProp) && okProp.ValueKind == JsonValueKind.True;
            if (!ok)
            {
                var error = root.TryGetProperty("error", out var e) && e.ValueKind == JsonValueKind.String
                    ? e.GetString()
                    : "unknown error";
                var errorCode = root.TryGetProperty("errorCode", out var ec) && ec.ValueKind == JsonValueKind.String
                    ? ec.GetString()
                    : null;
                var code = root.TryGetProperty("code", out var c)
                    ? c.ValueKind switch
                    {
                        JsonValueKind.Number => c.GetRawText(),
                        JsonValueKind.String => c.GetString(),
                        _ => null,
                    }
                    : null;
                return new CustomCallResponse(false, default, error ?? "unknown error", errorCode, code);
            }

            var data = root.TryGetProperty("data", out var d) && d.ValueKind != JsonValueKind.Null
                ? d.Clone()
                : default;
            return new CustomCallResponse(true, data, null, null, null);
        }
        catch (JsonException ex)
        {
            return CustomCallResponse.Fail("bad json: " + ex.Message);
        }
        finally
        {
            dv_string_free(ptr);
        }
    }

    [DllImport(Lib, EntryPoint = "dv_custom_call", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_custom_call(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string op,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string payload,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? key);

    private static string TakeString(IntPtr ptr)
    {
        if (ptr == IntPtr.Zero) return "{\"ok\":false,\"error\":\"null pointer from core\"}";
        try { return Marshal.PtrToStringUTF8(ptr) ?? "{\"ok\":false,\"error\":\"no text\"}"; }
        finally { dv_string_free(ptr); }
    }
}

public sealed record SourceConfig(
    string Id,
    string Name,
    string Kind,
    string Base,
    string Username,
    string Password,
    /// <summary>本地源把进度写这里；服务器源留空。</summary>
    string DataDir = "",
    /// <summary>网络服务器的 HTTP 代理（如 http://127.0.0.1:7890）；空 = 直连。</summary>
    string Proxy = "",
    /// <summary>本地源的多个根目录；空时用 Base（老配置不用迁移）。</summary>
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    List<string>? Paths = null,
    /// <summary>网络服务器的备用线路；Base 是当前使用的那条。</summary>
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    List<string>? Lines = null,
    /// <summary>线路的自定义显示名，键是配置里原样的 URL；缺省 = 核心默认名。</summary>
    [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    Dictionary<string, string>? LineNames = null,
    /// <summary>网盘凭据的不透明 JSON；存盘时由 AppSettings 走 DPAPI，不写明文。</summary>
    string? Credential = null,
    /// <summary>登录后拿到的账号显示名；非机密。</summary>
    string? Account = null,
    /// <summary>网盘根目录 id，默认 0。界面暂不暴露。</summary>
    string? RootId = null,
    /// <summary>STRM 库是否允许联网刮削（TMDB）。默认关。</summary>
    bool OnlineScrape = false)
{
    /// <summary>所有线路：当前地址在前，其余按保存顺序，去空去重。</summary>
    [JsonIgnore]
    public IReadOnlyList<string> AllLines
    {
        get
        {
            var all = new List<string>();
            void Add(string? line)
            {
                var text = line?.Trim() ?? "";
                if (text.Length > 0 && !all.Contains(text))
                {
                    all.Add(text);
                }
            }

            Add(Base);
            foreach (var line in Lines ?? new List<string>())
            {
                Add(line);
            }

            return all;
        }
    }

    /// <summary>换一条当前线路：选中的放进 Base，其余按原顺序留作备用。</summary>
    public SourceConfig WithActiveLine(string line)
    {
        var active = line.Trim();
        var rest = AllLines.Where(item => item != active).ToList();
        return this with { Base = active, Lines = rest.Count > 0 ? rest : null };
    }
}

public sealed record SourceInfoDto(string Id, string Name, string Kind);

/// <summary>并行建连的单个结果：连没连上、耗时多久、网络往返延迟多少毫秒。</summary>
public sealed record SourceConnectDto(
    string Id,
    string Name,
    string Kind,
    bool Ok,
    string? Error,
    long Ms,
    long? LatencyMs,
    /// <summary>这次真正连上的线路（多线路源自动换过之后就是新线路）。</summary>
    string? Base = null,
    bool OfflineIndex = false);

public sealed record MediaLibraryDto(
    string Id,
    string Title,
    string SourceId,
    string? PosterPath,
    string Category,
    int? ItemCount = null);

public sealed record HomeFeedDto(List<HomeSectionDto> Sections);

public sealed record HomeSectionDto(
    string Id,
    string Title,
    string Kind,
    string? MoreId,
    List<MediaItemDto> Items,
    string? MoreTarget = null,
    int? ItemCount = null);

public sealed record FilterOptionDto(string Value, string Label);

public sealed record FilterDefinitionDto(
    string Key,
    string Label,
    string Type,
    List<FilterOptionDto> Options,
    string? DependsOn);

public sealed record LiveProgrammeDto(
    string Id,
    string Title,
    string? Description,
    string? PosterPath,
    long StartMs,
    long? EndMs,
    bool CanCatchup,
    bool IsLive,
    string? PlayItemId)
{
    internal static LiveProgrammeDto? Current(IReadOnlyList<LiveProgrammeDto> programmes, long nowMs) =>
        programmes.LastOrDefault(p => p.StartMs <= nowMs && p.EndMs > nowMs)
        ?? programmes.FirstOrDefault(p => p.IsLive && p.StartMs <= nowMs && p.EndMs is null);

    internal string? CatchupItemId(string channelId, long nowMs) =>
        CanCatchup && !IsLive && EndMs is { } end && StartMs < end && end <= nowMs &&
        !string.IsNullOrWhiteSpace(PlayItemId) && PlayItemId != channelId
            ? PlayItemId
            : null;
}

public sealed record PagedDto<T>(List<T> Items, int Total, int Page, int PageSize, bool? HasMore = null,
    string? NextCursor = null, SearchMetaDto? Meta = null)
{
    /// <summary>
    /// 是否还有下一页。新核心显式给 <see cref="HasMore"/>（自定义源拿不到总数，
    /// 不能把首批条数当总数）；老源 / 旧核心省略时沿用 total 口径。
    /// </summary>
    public bool More => HasMore ?? (Page * PageSize < Total);

    /// <summary>可展示的真实总数；负数、或条目存在但 total 为 0 的未知占位都当没有。</summary>
    public int? KnownTotal => Total < 0 || (Total == 0 && Items.Count > 0) ? null : Total;
}

/// <summary>列表筛选与排序。字段名与核心的 ListQuery 对齐（camelCase）。</summary>
public sealed record ListQuery
{
    /// <summary>tv / movie / folder；空表示不按类型过滤。</summary>
    public List<string> Kinds { get; init; } = new();

    /// <summary>风格 id，来自 Genres()。</summary>
    public string? Genre { get; init; }

    /// <summary>name / added / release / rating / episode。</summary>
    public string? Sort { get; init; }

    public bool Descending { get; init; }

    /// <summary>是否穿过中间层级递归取子项（整部剧一次列出所有集）。</summary>
    public bool Recursive { get; init; }

    /// <summary>自定义源 v2 的动态筛选值；普通适配器忽略。</summary>
    public Dictionary<string, JsonElement> Filters { get; init; } = new();

    /// <summary>自定义源 v2 的不透明分页游标。</summary>
    public string? Cursor { get; init; }
}

public sealed record GenreDto(string Id, string Title);

public sealed record MediaItemDto(
    string Id,
    string Title,
    string Kind,
    string SourceId,
    string? PosterPath,
    string? ParentId,
    string? ParentTitle,
    int? Year,
    long? RuntimeSeconds,
    double Progress,
    bool IsFavorite,
    /// <summary>是否已看完（Emby / 飞牛 透传）；源不支持时是 null。选集卡据此打「已看」标记。</summary>
    bool? IsWatched,
    string? Overview,
    string? Resolution,
    long? LastPlayed,
    int? SeasonNumber,
    int? EpisodeNumber,
    int? EpisodeCount,
    int? LocalEpisodeCount,
    int? SeasonCount,
    double? Rating,
    string? ReleaseDate,
    string? Status,
    string? BackdropPath,
    string? SingleChildId,
    /// <summary>同一部片在各源的条目；聚合搜索填，其它地方是空数组。</summary>
    List<ItemSourceDto>? Sources = null,
    string? TmdbId = null,
    string? ImdbId = null,
    string? GroupKey = null);

/// <summary>同一部片在某个源里的条目（搜索结果的多来源）。</summary>
public sealed record ItemSourceDto(
    string ItemId,
    string SourceId,
    string SourceName,
    string? Resolution,
    double Progress,
    string? Label = null,
    bool Available = true);

public sealed record SearchMetaDto(int? IndexedCount = null, int? TotalCount = null,
    bool? Indexing = null, bool? Degraded = null);

public sealed record DiscoveryDto(List<MediaItemDto> Items, int Total, List<string> Errors, bool More,
    string? NextCursor = null, SearchMetaDto? Meta = null);

/// <summary>搜索时没有响应的源。</summary>
public sealed record SourceFailureDto(
    string SourceId,
    string SourceName,
    string Error);

/// <summary>聚合搜索结果：去重后的条目 + 失败的源。</summary>
public sealed record SearchResultDto(
    List<MediaItemDto> Items,
    List<SourceFailureDto>? Failed = null);

public sealed record MediaDetailDto(
    string Id,
    string Title,
    string Kind,
    string? OriginalTitle,
    string? Overview,
    string? PosterPath,
    string? BackdropPath,
    string? LogoPath,
    double? Rating,
    string? ReleaseDate,
    long? RuntimeSeconds,
    int? SeasonCount,
    int? LocalSeasonCount,
    int? EpisodeCount,
    int? LocalEpisodeCount,
    string? Status,
    string? Resolution,
    string? AudioType,
    string? ColorRange,
    string? PlayItemId,
    string? SingleChildId,
    bool? IsFavorite,
    bool? IsWatched,
    /// <summary>外部库 id（Emby / Jellyfin 的 ProviderIds）：Trakt 精确匹配、详情页链接用。</summary>
    string? TmdbId,
    string? ImdbId,
    /// <summary>Per-item 风格标签：服务器给了就提取，源没有数据时为 null。</summary>
    string[]? Genres,
    /// <summary>上一级条目 id：季 → 剧集。播放记录只带季 id 时靠它上溯整部剧。</summary>
    string? ParentId,
    string? NextItemId = null);

public sealed record PersonDto(
    string Id,
    string Name,
    string? Role,
    string? Job,
    string? ImagePath);

public sealed record MediaInfoDto(
    VideoInfoDto? Video,
    List<AudioInfoDto> Audios,
    List<SubtitleInfoDto> Subtitles,
    string? Path,
    long? SizeBytes,
    long? AddedAt);

/// <summary>详情页一次取全：媒体信息 + 播放源；两边各自可能为空。</summary>
public sealed record MediaBundleDto(MediaInfoDto? Info, PlaySourceDto? Play);

public sealed record SubtitleInfoDto(
    string? Title,
    string? Language,
    string? Codec,
    string? Format,
    bool IsDefault,
    bool IsBitmap,
    bool IsExternal);

public sealed record VideoInfoDto(
    string? Title,
    string? Codec,
    int? Width,
    int? Height,
    double? FrameRate,
    long? BitRate,
    string? ColorRange,
    string? Profile,
    double? Level,
    string? AspectRatio,
    bool? Interlaced,
    int? BitDepth,
    string? PixelFormat,
    bool DolbyVision);

public sealed record AudioInfoDto(
    string? Title,
    string? Language,
    string? Codec,
    string? Profile,
    string? Layout,
    long? BitRate,
    int? Channels,
    int? SampleRate,
    bool IsDefault,
    bool IsExternal);

// PlayRecordDto 拆到 Services/PlayRecordDto.cs：hero 续播匹配（HeroResumeMatch）
// 要在测试工程里引用它，那个工程不能拖上整个 P/Invoke 的 MediaCore。

public sealed record HttpHeaderDto(string Name, string Value);

/// <summary>Dolby Vision P7 的增强层类型：<c>ElType</c> 是 "fel" / "mel"。</summary>
public sealed record DoviProbeDto(int Profile, string ElType, bool DisableResidual);

public sealed record ImageSourceDto(
    string Url,
    List<HttpHeaderDto> Headers,
    /// <summary>服务器设的 HTTP 代理；空 = 直连。</summary>
    string? Proxy = null,
    /// <summary>P3 同步图片对象 ID；本机未缓存时需要先按需拉取。</summary>
    string? ObjectId = null);

public sealed record AudioTrackDto(
    string Guid,
    string? Language,
    string? Codec,
    string? Profile,
    int Channels,
    bool IsDefault);

public sealed record SubtitleTrackDto(
    string Guid,
    string? Language,
    string? Codec,
    string? Format,
    bool IsExternal,
    bool IsBitmap,
    /// <summary>外挂字幕的下载地址；内嵌字幕为空。请求头用 PlaySourceDto.Headers。</summary>
    string? Url = null);

public sealed record PlaySourceDto(
    string ItemId,
    string Title,
    string Url,
    List<HttpHeaderDto> Headers,
    bool IsDirect,
    bool Disc,
    string MediaGuid,
    string? VideoGuid,
    string? AudioGuid,
    string? SubtitleGuid,
    long PositionSeconds,
    long DurationSeconds,
    string? Overview,
    string? PosterPath,
    string? Resolution,
    string? ColorRange,
    bool DolbyVision,
    string? VideoCodec,
    string? AudioCodec,
    List<AudioTrackDto> AudioStreams,
    List<SubtitleTrackDto> SubtitleStreams,
    /// <summary>服务器设的 HTTP 代理；空 = 直连。播放请求也走它。</summary>
    string? Proxy = null,
    /// <summary>ClearKey CENC-DASH 的外挂音轨；播放端交给 mpv `--audio-file`。</summary>
    string? AudioUrl = null,
    /// <summary>ClearKey CENC 的临时解密密钥（hex）；只用于本次播放。</summary>
    string? DecryptionKey = null);

/// <summary>Plex 网页登录开始：会话 id + 要打开的官方登录页。</summary>
public sealed record PlexLoginStartDto(string Session, string AuthUrl, int PollAfterMs = 2000);

/// <summary>该 Plex 账号可见的一台服务器。Base 与 Token 可直接拼成源配置。</summary>
/// <summary>一条线路。字段与核心 `lines::LineInfo` 一致（camelCase）。</summary>
public sealed record LineInfoDto(
    string Url,
    string Name,
    string Kind,
    string KindLabel,
    string Scheme,
    string Host,
    int Port,
    string Address,
    bool Current);

public sealed record LineInfoListDto(List<LineInfoDto> Lines);

/// <summary>测速后的线路。</summary>
public sealed record ProbedLineDto(
    string Url,
    string Name,
    string Kind,
    string KindLabel,
    string Scheme,
    string Host,
    int Port,
    string Address,
    bool Current,
    bool Reachable,
    int? LatencyMs,
    string LatencyTone);

public sealed record LineProbeReportDto(List<ProbedLineDto> Lines, string? Best);

/// <summary>库统计（卡片上的「电影:N 剧集:N」）。拿不到的字段为 null。</summary>
public sealed record SourceCountsDto(long? Movies, long? Series)
{
    public bool IsEmpty => Movies is null && Series is null;

    /// <summary>
    /// 「电影:5234  剧集:859」；直接十进制整数，不加千分位，也不跟系统区域走。
    /// 两项都没有返回 null。
    /// </summary>
    public string? DisplayText
    {
        get
        {
            var parts = new List<string>();
            if (Movies is { } movies)
            {
                parts.Add("电影:" + movies.ToString(System.Globalization.CultureInfo.InvariantCulture));
            }
            if (Series is { } series)
            {
                parts.Add("剧集:" + series.ToString(System.Globalization.CultureInfo.InvariantCulture));
            }
            return parts.Count == 0 ? null : string.Join("  ", parts);
        }
    }
}

public sealed record PlexServerDto(
    string MachineId,
    string Name,
    string Base,
    string Token,
    bool Owned,
    bool Online,
    bool HttpsRequired,
    string? ProductVersion,
    List<string> Lines);

public sealed record CloudQrDto(int Size, List<string> Rows);

public sealed record CloudLoginAppDto(string Id, string Label, bool Recommended);

public sealed record CloudAccountDto(
    string UserId,
    string UserName,
    bool IsVip,
    string? MemberType,
    string? AvatarUrl);

/// <summary>开始网盘登录的结果；Credential 只在 Cookie 直登时出现。</summary>
public sealed record CloudLoginStartDto(
    string Session,
    string Kind,
    string State,
    CloudQrDto? Qr,
    string Hint,
    int PollAfterMs,
    long ExpiresInMs,
    string App,
    string AppLabel,
    List<CloudLoginAppDto> Apps,
    CloudAccountDto? Account,
    string? Credential)
{
    public bool IsAuthorized => string.Equals(State, "authorized", StringComparison.Ordinal);
}

/// <summary>一次扫码轮询；authorized 时 Credential 只出现这一次。</summary>
public sealed record CloudLoginPollDto(
    string State,
    string Message,
    int PollAfterMs,
    CloudAccountDto? Account,
    string? Credential)
{
    public bool IsAuthorized => string.Equals(State, "authorized", StringComparison.Ordinal);
    public bool IsTerminal => State is "expired" or "canceled" or "failed";
}

/// <summary>一次登录轮询的结果。Phase: awaiting_user / authorized / expired。</summary>
public sealed record PlexLoginPollDto(string Phase, List<PlexServerDto> Servers, int PollAfterMs)
{
    public bool IsAuthorized => string.Equals(Phase, "authorized", StringComparison.Ordinal);
    public bool IsExpired => string.Equals(Phase, "expired", StringComparison.Ordinal);
}

/// <summary>dv_custom_call 的统一响应外壳：ok/data 或 error/errorCode/code。</summary>
public sealed record CustomCallResponse(
    bool Ok,
    JsonElement Data,
    string? Error,
    string? ErrorCode,
    string? Code)
{
    public static CustomCallResponse Fail(string error, string? errorCode = null, string? code = null) =>
        new(false, default, error, errorCode, code);
}

public readonly record struct ApiResult<T>(bool Ok, T? Data, string? Error)
{
    public string? ErrorCode { get; init; }

    public bool Retryable { get; init; }

    public static ApiResult<T> Success(T data) => new(true, data, null);

    public static ApiResult<T> Fail(string error, string? errorCode = null, bool retryable = false) =>
        new(false, default, error) { ErrorCode = errorCode, Retryable = retryable };

    public T Value => Ok && Data is not null ? Data : throw new InvalidOperationException(Error);
}

/// <summary>dvplayer_media 动态库缺失或位数不对。</summary>
public sealed class MediaCoreMissingException : Exception
{
    public MediaCoreMissingException(Exception inner)
        : base($"无法加载共享核心 dvplayer_media.dll（应与 DvPlayer.exe 同目录）：{inner.Message}", inner)
    {
    }
}
