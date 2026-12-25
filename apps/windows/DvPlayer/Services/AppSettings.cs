using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace DvPlayer.Services;

/// <summary>本地配置：媒体源列表与上次选择。存 %LOCALAPPDATA%\dvplayer\settings.json。</summary>
public sealed class AppSettings
{
    private static readonly JsonSerializerOptions Json = new()
    {
        WriteIndented = true,
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
    };

    /// <summary>UI 线程和线程池都会 Save，写盘必须串行。</summary>
    private static readonly object SaveLock = new();

    /// <summary>凭据在文件里的前缀。旧配置没有前缀，按明文读，存的时候自动转成密文。</summary>
    private const string SealedPrefix = "dpapi:v1:";

    /// <summary>不弹任何 UI（后台保存时不能弹授权框）。</summary>
    private const int CryptProtectUiForbidden = 0x1;

    public List<SourceConfig> Sources { get; set; } = new();

    public string? LastSourceId { get; set; }

    /// <summary>上次选择自定义源文件的目录（导入与替换共用）。</summary>
    public string? LastCustomSourceFolder { get; set; }

    public Dictionary<string, LibraryCollageOptions> LibraryCollages { get; set; } = new();

    public LibraryCollageOptions CollageFor(string? sourceId) =>
        sourceId is not null && LibraryCollages.TryGetValue(sourceId, out var value) && value is not null
            ? value : new LibraryCollageOptions();

    /// <summary>启动时自动连接所有源。</summary>
    public bool AutoConnect { get; set; } = true;

    /// <summary>启动后先打开哪一页：sources / daily / records / search / settings。</summary>
    public string StartPage { get; set; } = "sources";

    /// <summary>导航面板开合态（v3.1 纯点击模型：☰ 胶囊展开 / 面板 ☰ 收回，
    /// 记住上次结果，下次启动恢复）。字段名沿用，避免动老配置。</summary>
    public bool RailPinned { get; set; }

    /// <summary>
    /// 点关闭按钮时收进系统托盘，不退出程序（连接和播放不中断）。
    /// 打开后任务栏托盘里常驻图标，右键菜单可以显示主界面或真正退出。
    /// </summary>
    public bool CloseToTray { get; set; }

    /// <summary>外观：system（跟随系统）/ dark / light。</summary>
    public string Appearance { get; set; } = "system";

    /// <summary>主题色：预设 id（amber / blue …）或 custom:RRGGBB。</summary>
    public string AccentColor { get; set; } = "amber";

    /// <summary>搜索页上次的查询词：切到别的页再回来、重启应用都还在。</summary>
    public string? SearchKeyword { get; set; }

    /// <summary>搜索页的最近搜索记录：最新在前，最多 10 条。</summary>
    public List<string> SearchHistory { get; set; } = new();

    /// <summary>
    /// 关闭跨源聚合搜索：全局搜索只查一个源，聚合与「全部」都不再跨源；
    /// 单源搜索与文件播放不受影响（R29）。
    /// </summary>
    public bool DisableCrossSource { get; set; }

    /// <summary>全局搜索 / 浏览上次用的范围（全部 / 单源 / 单库 / 聚合）。</summary>
    public SearchScopeSelection SearchScope { get; set; } = new();

    /// <summary>自定义聚合范围：只存对本机源 / 库的引用，不复制数据。</summary>
    public List<SearchAggregate> SearchAggregates { get; set; } = new();

    /// <summary>列表每页条数（媒体库与搜索共用）。</summary>
    public int PageSize { get; set; } = 60;

    /// <summary>列表卡片上是否显示分辨率角标。</summary>
    public bool ShowResolution { get; set; } = true;

    /// <summary>打开播放时是否从上次停下的位置继续。</summary>
    public bool ResumePlayback { get; set; } = true;

    /// <summary>剧集快播完时预加载下一集（提前取地址 + 预热连接）。</summary>
    public bool PrefetchNextEpisode { get; set; } = true;

    /// <summary>媒体库随机播放：开了首页库封面卡右下角出随机播放按钮，点一下从库里随机挑一条直接起播。</summary>
    public bool LibraryShuffle { get; set; }

    /// <summary>
    /// 每个源首页媒体库的顺序 / 别名 / 隐藏；key = sourceId，数组顺序 = 显示顺序。
    /// 只存本机偏好，不写回服务器。
    /// </summary>
    public Dictionary<string, List<HomeLibraryEntry>> HomeLibraries { get; set; } = new();

    /// <summary>播放窗置顶（播放页右上角图钉）：置顶后切到别的 App 也盖在上面。</summary>
    public bool AlwaysOnTop { get; set; }

    /// <summary>
    /// 播放音量（0–100）。默认 60；在播放窗口或设置页调过就写回这里，
    /// 之后的播放都按最后一次的值起播。
    /// </summary>
    public int PlaybackVolume { get; set; } = 60;

    /// <summary>画面比例：fit / fill / stretch / 16:9 / 4:3。</summary>
    public string? VideoAspect { get; set; }

    /// <summary>
    /// 字幕外观（字体 / 字号 / 粗体 / 透明度 / 描边 / 阴影 / 预设）。
    /// 新配置写这里；下面四项散字段只用于老配置迁移和旧版本回读。
    /// </summary>
    public SubtitleStyle? SubtitleStyle { get; set; }

    /// <summary>
    /// 字幕外观：设置页「字幕」或播放页「字幕样式」里调，跨文件保留。
    /// 主字幕字号倍数（1 = 原字幕大小，0.6–1.6）；位置 0–100，0 = 最上，100 = 默认底部。
    /// </summary>
    public double SubtitleScale { get; set; } = 1;
    public double SubtitlePosition { get; set; } = 100;

    /// <summary>
    /// 辅字幕（双语）字号相对主字幕的比例（0.8 = 主字幕的 80%，0.4–1.2）；
    /// 位置 0–100，默认 90（压在主字幕上方一点）。
    /// </summary>
    public double SecondarySubtitleRatio { get; set; } = 0.8;
    public double SecondarySubtitlePosition { get; set; } = 90;

    /// <summary>真正生效的字幕样式：新配置用嵌套对象，老配置用散字段补齐。</summary>
    [JsonIgnore]
    public SubtitleStyle EffectiveSubtitleStyle
    {
        get
        {
            var style = SubtitleStyle?.Clone() ?? new DvPlayer.Services.SubtitleStyle();
            if (SubtitleStyle is null)
            {
                style.Size = SubtitleScale;
                style.Position = SubtitlePosition;
                style.SecondaryRatio = SecondarySubtitleRatio;
                style.SecondaryPosition = SecondarySubtitlePosition;
            }

            return style.Normalized();
        }
    }

    /// <summary>播放缓冲上限（MB）。默认 512，设置页可选 256 / 512 / 1024 / 2048 / 4096。</summary>
    public int BufferSizeMb { get; set; } = 512;

    /// <summary>音频直通（AC3 / EAC3 / DTS / TrueHD 交给功放解码）。</summary>
    public bool AudioPassthrough { get; set; }

    /// <summary>HDR 直通（mpv 的 target-colorspace-hint，系统开了 HDR 才有效）。</summary>
    public bool HdrPassthrough { get; set; }

    /// <summary>
    /// HDR → SDR 的亮度参考（nits）。0 = 自动（跟随系统 SDR 白点，
    /// Windows 实测是 80 nit）。个别显示器观感不同时用户可以覆盖。
    /// </summary>
    public int HdrPeakNits { get; set; }

    /// <summary>音频输出设备（mpv audio-device 的名字）；空 = 系统默认。</summary>
    public string? AudioDevice { get; set; }

    /// <summary>
    /// 硬件解码 / D3D11 渲染用的显卡：DXGI 适配器描述（mpv <c>--d3d11-adapter</c>）；
    /// 空 = 自动（系统默认）。多显卡机器上让用户指定独显或集显。
    /// </summary>
    public string? VideoAdapter { get; set; }

    /// <summary>弹幕设置（开关 / 显示 / 源 / 关键词）。新配置写这里；
    /// 下面四个散字段只用于老配置迁移和旧版本回读。</summary>
    public DanmakuSettings? Danmaku { get; set; }

    /// <summary>弹幕默认开关。凭据不在这里：打包时写进程序集元数据
    /// （见 Services/DanmakuCredential.cs），用户不用填。</summary>
    public bool? DanmakuEnabled { get; set; }

    /// <summary>
    /// 弹幕显示区域：占画面高度的百分比（10–100，默认 50 = 半屏）。
    /// 预设为 100 / 75 / 50 / 25，其它值就是设置页的自定义百分比。
    /// 旧配置没有这个字段，反序列化时走默认值 50。
    /// </summary>
    public int DanmakuAreaPercent { get; set; } = 50;

    /// <summary>
    /// 弹幕字号：相对基准字号（XML 25 → 50px）的百分比，70–150，默认 100。
    /// 和显示区域无关：缩小区域只减少可用行数，不再把字缩小。
    /// </summary>
    public int DanmakuFontScalePercent { get; set; } = 100;

    /// <summary>
    /// 弹幕滚动速度：100 = 原来的 9 秒划过一屏；50 更慢（18 秒），200 更快（4.5 秒）。
    /// 只影响滚动弹幕，顶部 / 底部固定弹幕仍然显示 4 秒。
    /// </summary>
    public int DanmakuSpeedPercent { get; set; } = 100;

    /// <summary>真正生效的弹幕设置：新配置用嵌套对象；老配置用散字段补齐。</summary>
    [JsonIgnore]
    public DanmakuSettings EffectiveDanmaku
    {
        get
        {
            if (Danmaku is { } nested) return nested.Normalized();
            var legacy = new DanmakuSettings
            {
                Enabled = DanmakuEnabled ?? false,
                AreaPercent = DanmakuAreaPercent,
                FontPercent = DanmakuFontScalePercent,
                SpeedPercent = DanmakuSpeedPercent,
            };
            return legacy.Normalized();
        }
    }

    /// <summary>Trakt 观看记录同步：播放时自动 scrobble。</summary>
    public bool? TraktEnabled { get; set; }

    /// <summary>Trakt 应用凭据；留空就用打包时注入的程序集元数据。</summary>
    public string? TraktClientId { get; set; }
    public string? TraktClientSecret { get; set; }

    /// <summary>Trakt 账号 token（OAuth）。存盘时走 DPAPI 密封。</summary>
    public string? TraktAccessToken { get; set; }
    public string? TraktRefreshToken { get; set; }
    /// <summary>access token 的过期时间（Unix 秒）。</summary>
    public long? TraktExpiresAt { get; set; }
    public string? TraktUsername { get; set; }

    /// <summary>在线字幕（OpenSubtitles）。API Key 注册即得；用户名 / 密码可选。</summary>
    public string? OpenSubtitlesApiKey { get; set; }
    public string? OpenSubtitlesUsername { get; set; }
    public string? OpenSubtitlesPassword { get; set; }
    public string? SubtitleLanguages { get; set; }

    /// <summary>每日推荐：TMDB v3 API Key。留空 = 只显示豆瓣热门。</summary>
    public string? TmdbApiKey { get; set; }
    public Dictionary<string,JsonElement> ScrapePreferences { get; set; } = new();

    // —— WebDAV 选择性同步（字段与 macOS / Android 同名同语义） ——
    public string? SyncRemoteUrl { get; set; }
    public string? SyncUsername { get; set; }
    public string? SyncPassword { get; set; }
    public string? SyncPassphrase { get; set; }
    public List<string>? SyncCategories { get; set; }
    public bool? SyncCloudAuthBaselineReset { get; set; }
    public bool? SyncAllowHttp { get; set; }
    public int? SyncRefreshMinutes { get; set; }
    [System.Text.Json.Serialization.JsonIgnore]
    public string? LastSaveError { get; private set; }

    /// <summary>TMDB 专用代理（如 http://127.0.0.1:7897）。留空跟随系统代理；
    /// 只影响 TMDB 的 API 与海报，豆瓣 / MoviePilot 不走它。</summary>
    public string? TmdbProxy { get; set; }

    /// <summary>GitHub 加速代理前缀（如 https://gh-proxy.org/）：更新包下载走它。
    /// 空 = 直连。缺省给默认代理，老配置也自动用上。</summary>
    public string? GithubProxy { get; set; } = UpdateProxy.Default;

    /// <summary>MoviePilot 地址（如 https://moviepilot.example.com）。</summary>
    public string? MoviePilotUrl { get; set; }

    /// <summary>MoviePilot API Token；媒体源里没有的推荐条目用它订阅。</summary>
    public string? MoviePilotToken { get; set; }

    /// <summary>上次退出时的窗口尺寸与位置（DIP）。缺省 = 设计稿 1440×900 居中。</summary>
    public double? WindowWidth { get; set; }
    public double? WindowHeight { get; set; }
    public double? WindowLeft { get; set; }
    public double? WindowTop { get; set; }

    /// <summary>上次退出时是否最大化。</summary>
    public bool WindowMaximized { get; set; }

    public static string FilePath
    {
        get
        {
            var dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "dvplayer");
            Directory.CreateDirectory(dir);
            return Path.Combine(dir, "settings.json");
        }
    }

    public static AppSettings Load()
    {
        var path = FilePath;

        try
        {
            if (File.Exists(path))
            {
                var text = File.ReadAllText(path);
                var settings =
                    JsonSerializer.Deserialize<AppSettings>(text, Json) ?? new AppSettings();
                settings.Unseal();
                // 老配置可能把凭据写在地址里（smb://用户名:pass@host）：
                // 读进来就迁移进账号密码字段，之后挂载走字段，存盘也不再带密码落盘。
                settings.Sources = settings.Sources
                    .Select(StripInlineCredentials)
                    .ToList();
                settings.SubtitleStyle = settings.SubtitleStyle?.Normalized();
                settings.Danmaku = settings.Danmaku?.Normalized();
                settings.LibraryCollages ??= new();
                // 不要按本机源过滤：同步包里对方源的首页/封面配置要原样保留，
                // 再次导出时带回去，否则会被核心当成「已删除」并报冲突。
                settings.LibraryCollages = settings.LibraryCollages
                    .Where(entry => entry.Value is not null)
                    .ToDictionary(entry => entry.Key, entry => entry.Value, StringComparer.Ordinal);
                settings.HomeLibraries ??= new();
                settings.HomeLibraries = settings.HomeLibraries
                    .Where(entry => entry.Value is not null)
                    .ToDictionary(entry => entry.Key, entry => entry.Value, StringComparer.Ordinal);
                // 搜索范围 / 聚合只引用本机源与库：这里只做结构归一，
                // 引用失效（源或库被删）由 SearchScopes.Resolve 退到可用范围。
                SearchScopes.Normalize(settings);
                return settings;
            }
        }
        catch (Exception ex)
        {
            // 配置损坏就当空的，不让启动失败；但先备份坏文件：
            // 否则下一次 Save() 会把空对象写回去，源和凭据全没了。
            try
            {
                var backup = path + ".broken-" + DateTime.Now.ToString("yyyyMMddHHmmss");
                File.Move(path, backup, overwrite: true);
                Trace.Write($"settings load failed, moved to {backup}: {ex.Message}");
            }
            catch (Exception)
            {
                // 备份都失败就维持原状，至少别让启动崩掉。
            }
        }

        return new AppSettings();
    }

    public bool Save()
    {
        lock (SaveLock)
        {
            var path = FilePath;
            var temp = path + ".tmp";

            try
            {
                // 先写临时文件再原子替换：写到一半崩溃/断电不会留下半截 JSON。
                // 凭据用当前用户的 DPAPI 密钥加密：配置文件被拷走 / 被别的账户读到也解不开。
                File.WriteAllText(temp, JsonSerializer.Serialize(SealedForStorage(), Json));
                File.Move(temp, path, overwrite: true);
                LastSaveError = null;
                return true;
            }
            catch (Exception ex)
            {
                // fail-closed：凭据加密失败时绝不写明文配置。
                LastSaveError = ex.Message;
                try { File.Delete(temp); } catch (Exception) { }
                return false;
            }
        }
    }

    // —— 凭据保护（DPAPI，按当前 Windows 用户） ——

    /// <summary>存盘用的副本：内存里的对象不变，只把要落盘的凭据换成密文。</summary>
    private AppSettings SealedForStorage()
    {
        var copy = (AppSettings)MemberwiseClone();
        // 同步散字段：新版写嵌套 subtitleStyle，旧版本仍读这四项，降级时不丢字号位置。
        var subtitleStyle = EffectiveSubtitleStyle;
        copy.SubtitleStyle = subtitleStyle;
        copy.SubtitleScale = subtitleStyle.Size;
        copy.SubtitlePosition = subtitleStyle.Position;
        copy.SecondarySubtitleRatio = subtitleStyle.SecondaryRatio;
        copy.SecondarySubtitlePosition = subtitleStyle.SecondaryPosition;
        // 弹幕同理：新版写嵌套 danmaku，旧版本仍读这四个散字段。
        // 自定义源地址常带 token（自建 danmu_api），嵌套对象里的地址
        // 与其余凭据同口径走 DPAPI，不明文落盘。
        var danmaku = EffectiveDanmaku;
        copy.Danmaku = danmaku.SealedUrls(Seal);
        copy.DanmakuEnabled = danmaku.Enabled;
        copy.DanmakuAreaPercent = danmaku.AreaPercent;
        copy.DanmakuFontScalePercent = danmaku.FontPercent;
        copy.DanmakuSpeedPercent = danmaku.SpeedPercent;
        copy.Sources = (Sources ?? new List<SourceConfig>())
            .Select(source =>
            {
                // 先把地址里内联的凭据拆进账号密码字段再密封：
                // 落盘的地址不带密码，口令走既有 DPAPI 路径。
                var stripped = StripInlineCredentials(source);
                // 自定义源不再保存导入密钥；Credential 只保留既有通用凭据的密封路径。
                return stripped with
                {
                    Password = Seal(stripped.Password),
                    Credential = Seal(stripped.Credential),
                };
            })
            .ToList();
        copy.OpenSubtitlesPassword = Seal(OpenSubtitlesPassword);
        copy.OpenSubtitlesApiKey = Seal(OpenSubtitlesApiKey);
        copy.TraktClientSecret = Seal(TraktClientSecret);
        copy.TraktAccessToken = Seal(TraktAccessToken);
        copy.TraktRefreshToken = Seal(TraktRefreshToken);
        copy.TmdbApiKey = Seal(TmdbApiKey);
        copy.SyncPassword = Seal(SyncPassword);
        copy.SyncPassphrase = Seal(SyncPassphrase);
        copy.MoviePilotToken = Seal(MoviePilotToken);
        return copy;
    }

    /// <summary>
    /// 把地址里内联的「用户名:密码@」拆进账号密码字段，地址只留无凭据部分。
    /// 老配置加载迁移与存盘前剥离共用；不支持内联凭据的类型原样返回。
    /// 字段与地址同时有值时字段优先（与 NetMount.ParseSmb 口径一致），
    /// 拆出来的密码随后走既有 Seal 路径，不落明文。
    /// </summary>
    private static SourceConfig StripInlineCredentials(SourceConfig source)
    {
        if (!NetMount.SupportsInlineCredentials(source.Kind))
        {
            return source;
        }

        var (address, inlineUser, inlinePass) = NetMount.SplitInlineCredentials(
            source.Base, source.Username, source.Password);
        return source with
        {
            Base = address,
            Username = inlineUser.Length > 0 ? inlineUser : source.Username,
            Password = inlinePass.Length > 0 ? inlinePass : source.Password,
        };
    }

    /// <summary>读到内存的副本：旧版明文原样保留，下次保存时自动转成密文。</summary>
    private void Unseal()
    {
        Sources = (Sources ?? new List<SourceConfig>())
            .Select(source => source with
            {
                Password = Unseal(source.Password),
                Credential = Unseal(source.Credential),
            })
            .ToList();
        OpenSubtitlesPassword = Unseal(OpenSubtitlesPassword);
        OpenSubtitlesApiKey = Unseal(OpenSubtitlesApiKey);
        TraktClientSecret = Unseal(TraktClientSecret);
        TraktAccessToken = Unseal(TraktAccessToken);
        TraktRefreshToken = Unseal(TraktRefreshToken);
        TmdbApiKey = Unseal(TmdbApiKey);
        MoviePilotToken = Unseal(MoviePilotToken);
        // 同步口令与 WebDAV 密码在保存时被 Seal；读取时必须解开，
        // 否则第二次启动会把密文当口令发给核心（INVALID_PASSPHRASE）。
        SyncPassword = Unseal(SyncPassword);
        SyncPassphrase = Unseal(SyncPassphrase);
        // 弹幕自定义源地址同口径：带密封前缀的解开，老配置明文原样保留。
        Danmaku = Danmaku?.UnsealedUrls(Unseal);
    }

    private static string Seal(string? value)
    {
        if (string.IsNullOrEmpty(value))
        {
            return string.Empty;
        }

        if (value.StartsWith(SealedPrefix, StringComparison.Ordinal))
        {
            return value;
        }

        var bytes = Encoding.UTF8.GetBytes(value);
        var handle = GCHandle.Alloc(bytes, GCHandleType.Pinned);
        try
        {
            var input = new DataBlob { Size = bytes.Length, Data = handle.AddrOfPinnedObject() };
            if (!CryptProtectData(ref input, "dvplayer", IntPtr.Zero, IntPtr.Zero, IntPtr.Zero,
                    CryptProtectUiForbidden, out var output))
            {
                // fail-closed：DPAPI 不可用时拒绝落盘，不把口令/凭据退化成明文。
                throw new InvalidOperationException("凭据加密失败，未保存设置");
            }

            try
            {
                var sealedBytes = new byte[output.Size];
                Marshal.Copy(output.Data, sealedBytes, 0, output.Size);
                return SealedPrefix + Convert.ToBase64String(sealedBytes);
            }
            finally
            {
                LocalFree(output.Data);
            }
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException("凭据加密失败，未保存设置", ex);
        }
        finally
        {
            handle.Free();
        }
    }

    private static string Unseal(string? value)
    {
        if (string.IsNullOrEmpty(value))
        {
            return string.Empty;
        }

        // 没有前缀 = 旧版明文配置。
        if (!value.StartsWith(SealedPrefix, StringComparison.Ordinal))
        {
            return value;
        }

        byte[] sealedBytes;
        try
        {
            sealedBytes = Convert.FromBase64String(value[SealedPrefix.Length..]);
        }
        catch (FormatException)
        {
            return string.Empty;
        }

        var handle = GCHandle.Alloc(sealedBytes, GCHandleType.Pinned);
        try
        {
            var input = new DataBlob
            {
                Size = sealedBytes.Length,
                Data = handle.AddrOfPinnedObject(),
            };
            if (!CryptUnprotectData(ref input, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero,
                    CryptProtectUiForbidden, out var output))
            {
                // 配置文件被拷到别的用户 / 别的机器：解不开就当没填密码，
                // 别让整份配置读不出来（源列表、其它设置都还在）。
                return string.Empty;
            }

            try
            {
                var plain = new byte[output.Size];
                Marshal.Copy(output.Data, plain, 0, output.Size);
                return Encoding.UTF8.GetString(plain);
            }
            finally
            {
                LocalFree(output.Data);
            }
        }
        catch (Exception)
        {
            return string.Empty;
        }
        finally
        {
            handle.Free();
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DataBlob
    {
        public int Size;
        public IntPtr Data;
    }

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptProtectData(
        ref DataBlob dataIn, string? description, IntPtr optionalEntropy,
        IntPtr reserved, IntPtr prompt, int flags, out DataBlob dataOut);

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptUnprotectData(
        ref DataBlob dataIn, IntPtr description, IntPtr optionalEntropy,
        IntPtr reserved, IntPtr prompt, int flags, out DataBlob dataOut);

    [DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr memory);
}
