using System.Reflection;

namespace DvPlayer.Services;

/// <summary>一个源的连接结果，设置页与顶栏用它显示状态。</summary>
/// <param name="LatencyMs">网络往返延迟（毫秒）；本地源或探测失败为 null。</param>
/// <param name="ConnectedAt">这次连上的时刻，卡片上显示 HH:mm。</param>
/// <param name="Ms">建连（含登录）耗时，毫秒；只进日志。</param>
/// <param name="Connecting">这个源还在建连，卡片显示「正在连接…」。</param>
public sealed record SourceConnection(
    string Id,
    string Name,
    string Kind,
    bool Ok,
    string? Error,
    long? LatencyMs = null,
    DateTime? ConnectedAt = null,
    long? Ms = null,
    bool Connecting = false);

/// <summary>进程级服务容器。正式项目会用依赖注入，这里先保持简单。</summary>
public sealed class AppServices
{
    public static AppServices Instance { get; } = new();

    /// <summary>
    /// 应用版本：打包脚本用 <c>-p:Version</c> 写进程序集，本地未打包的构建是 1.0.0。
    /// 以前关于页和侧栏都写死 0.1.0，出了 0.1.4 的包界面还显示 0.1.0。
    /// </summary>
    public static string AppVersion { get; } = ReadAppVersion();

    private AppServices()
    {
        Settings = AppSettings.Load();
        // 顶栏搜索框不接上次的词：历史里已经有了，重启别带回来。
        // 内存里清空；会话内切页续搜照旧（搜索页会现写这个字段）。
        Settings.SearchKeyword = null;
    }

    public AppSettings Settings { get; }

    /// <summary>连接串行化：自动连接与手点「连接」可能同时进来。</summary>
    private readonly SemaphoreSlim _connectGate = new(1, 1);

    /// <summary>聚合句柄：内部持有所有已连上的源。</summary>
    public MediaCore? Core { get; private set; }

    /// <summary>每个配置源的连接结果（失败的也留着，好让设置页说明原因）。</summary>
    public IReadOnlyList<SourceConnection> Connections { get; private set; } = Array.Empty<SourceConnection>();

    /// <summary>顶栏那一行：一个源显示名字，多个源显示数量。</summary>
    public string SourceSummary
    {
        get
        {
            // Connections 会被核心回调线程整体替换：先取快照，避免两次读取拿到不同数组。
            var snapshot = Connections;
            return snapshot.Count(c => c.Ok) switch
            {
                0 => "未连接",
                1 => snapshot.First(c => c.Ok).Name,
                var n => $"{n} 个源",
            };
        }
    }

    /// <summary>共享核心版本号；DLL 缺失时返回 null。</summary>
    public string? CoreVersion
    {
        get
        {
            try
            {
                return MediaCore.Version();
            }
            catch (Exception)
            {
                return null;
            }
        }
    }

    private static string ReadAppVersion()
    {
        var assembly = typeof(AppServices).Assembly;
        var info = assembly
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?
            .InformationalVersion;
        if (!string.IsNullOrWhiteSpace(info))
        {
            // 带 SourceLink 时会追加 +<commit>，界面上只留版本号。
            var plus = info.IndexOf('+');
            return plus > 0 ? info[..plus] : info;
        }

        return assembly.GetName().Version?.ToString(3) ?? "未知";
    }

    public bool IsConnected => Core is { IsValid: true };

    /// <summary>
    /// 连接状态变化。冷启动时页面先加载、登录后完成，页面靠这个事件重新拉数据，
    /// 否则首页会一直停在「未连接媒体源」。
    /// </summary>
    public event EventHandler? ConnectionChanged;

    /// <summary>
    /// 把所有配置好的源接进聚合句柄。单个源失败不影响其它源：
    /// 只要有一个连上就算成功，失败的会在设置页标出来。
    /// </summary>
    public async Task<(bool Ok, string? Error)> ConnectAllAsync()
    {
        // 两轮并发连接会各建一个 hub，后完成的覆盖 Core，先完成的永远不释放。
        await _connectGate.WaitAsync().ConfigureAwait(false);
        try
        {
            return await ConnectAllCoreAsync().ConfigureAwait(false);
        }
        finally
        {
            _connectGate.Release();
        }
    }

    private async Task<(bool Ok, string? Error)> ConnectAllCoreAsync()
    {
        Core?.Dispose();
        Core = null;

        var configs = Settings.Sources.ToList();
        if (configs.Count == 0)
        {
            Connections = Array.Empty<SourceConnection>();
            return (false, "还没有配置媒体源");
        }

        MediaCore? core;
        try
        {
            core = MediaCore.Create();
        }
        catch (MediaCoreMissingException ex)
        {
            return (false, ex.Message);
        }

        if (core is null)
        {
            return (false, "无法加载共享核心 dvplayer_media（检查 DLL 是否在输出目录）");
        }

        // hub 一建好就交给界面：核心那边「谁连完谁先挂」，先连上的源可以立刻
        // 出首页，不用等最慢的那个（慢源可能几十秒才超时）。还没出结果的源在
        // Connections 里是 Connecting，页面按「正在连接」显示，不会画成空首页。
        Core = core;

        // 每个源先以「正在连接」出现在列表里，之后谁先连完谁先变状态，
        // 不用等最慢的那个（以前是全部完成才一次性写结果）。
        var gate = new object();
        var results = configs
            .Select(c => new SourceConnection(c.Id, c.Name, c.Kind, false, null, Connecting: true))
            .ToList();
        var indexById = configs
            .Select((c, i) => (c.Id, i))
            .ToDictionary(x => x.Id, x => x.i);

        void Publish()
        {
            ConnectionChanged?.Invoke(this, EventArgs.Empty);
        }

        void Update(SourceConnection connection)
        {
            lock (gate)
            {
                results[indexById[connection.Id]] = connection;
                Connections = results.ToArray();
            }

            // 逐源记录：日志里应该看到快源先 ok、慢源后 ok，而不是最后一起出现。
            // 带上类型和耗时，排查某个源为什么慢 / 为什么被服务端拒绝时不用再猜。
            Trace.Write($"source {connection.Name} ({connection.Kind}) -> " +
                        (connection.Connecting ? "connecting"
                            : connection.Ok
                                ? $"ok in {connection.Ms?.ToString() ?? "-"} ms"
                                : $"fail in {connection.Ms?.ToString() ?? "-"} ms: {connection.Error}"));
            Publish();
        }

        Connections = results.ToArray();

        // 先让侧栏 / 服务器页把所有源标成「正在连接」（灰点），
        // 之后谁先连完谁先变绿，不用一开始全显示成失败的红点。
        Publish();

        // 文件协议源（SMB / NFS / WebDAV）先让系统挂载，再当本地目录接核心。
        // 挂载也是网络等待，同样每个源一个 Task 并行做，失败的这个源立刻标出来。
        var effective = new SourceConfig?[configs.Count];
        var mountErrors = new string?[configs.Count];
        await Task.WhenAll(configs.Select(async (config, i) =>
        {
            try
            {
                effective[i] = await Task.Run(() => NetMount.Prepare(config)).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                mountErrors[i] = ex.Message;
                Trace.Write("mount " + DescribeSource(config) + " -> fail: " + ex.Message);
                Update(new SourceConnection(config.Id, config.Name, config.Kind, false, ex.Message));
            }
        })).ConfigureAwait(false);

        // 挂好的一次性交给核心：核心内部每个源一个线程建连，谁先连完谁先回调。
        // 注意：Where 里的 i 是原序列下标，Select 再取 i 会是过滤后的下标。
        // 之前一版因此把 null 塞进 toConnect（挂载失败源不在末尾时），随后 config.Id 空引用崩溃。
        var toConnect = configs
            .Select((config, i) => (Config: config, Index: i))
            .Where(x => mountErrors[x.Index] is null && effective[x.Index] is not null)
            .Select(x => effective[x.Index]!)
            .ToList();

        // 建连前把每个源的地址 / 账号形态写进日志：登录失败时不用再问用户填了什么。
        // 口令只记有没有和多长（能看出粘贴时多带了空格 / 换行），不记原文。
        foreach (var config in toConnect)
        {
            Trace.Write("connect " + DescribeSource(config));
        }

        ApiResult<List<SourceConnectDto>> batch;
        var watch = System.Diagnostics.Stopwatch.StartNew();
        try
        {
            batch = toConnect.Count == 0
                ? ApiResult<List<SourceConnectDto>>.Success(new List<SourceConnectDto>())
                : await Task.Run(() => core.AddManyStream(toConnect, dto =>
                {
                    Update(new SourceConnection(
                        dto.Id,
                        dto.Name,
                        dto.Kind,
                        dto.Ok,
                        dto.Ok ? null : dto.Error ?? "连接失败",
                        dto.LatencyMs,
                        dto.Ok ? DateTime.Now : null,
                        Ms: dto.Ms));
                })).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            batch = ApiResult<List<SourceConnectDto>>.Fail("调用共享核心失败：" + ex.Message);
        }
        watch.Stop();

        // 核心整体失败时，还没拿到单独结果的源统一标失败。
        if (!batch.Ok)
        {
            foreach (var config in toConnect)
            {
                Update(new SourceConnection(
                    config.Id, config.Name, config.Kind, false, batch.Error ?? "连接失败"));
            }
        }

        // 并行连接的总耗时应接近最慢的那个源，而不是各源相加；日志留着对比。
        Trace.Write(batch.Ok
            ? $"connect {toConnect.Count} source(s) in {watch.ElapsedMilliseconds} ms: " +
              string.Join("; ", batch.Data!.Select(c =>
                  $"{c.Name} ok={c.Ok} ms={c.Ms} latency={c.LatencyMs?.ToString() ?? "-"}"))
            : "connect failed: " + batch.Error);

        List<SourceConnection> snapshot;
        lock (gate)
        {
            snapshot = results.ToList();
        }

        // 还有源停在「正在连接」说明核心没回报（异常路径），按失败处理。
        for (var i = 0; i < snapshot.Count; i++)
        {
            if (snapshot[i].Connecting)
            {
                var config = configs[i];
                snapshot[i] = new SourceConnection(
                    config.Id, config.Name, config.Kind, false, "核心未返回该源的连接结果");
            }
        }

        results = snapshot;
        Connections = snapshot;

        // 多线路源自动换过线路：把能用的那条记下来，下次启动先试它。
        // 这里已经在后台线程（上面是 ConfigureAwait(false)）：Sources 归界面线程管，
        // 先在界面线程上写回，免得和保存 / 删除 / 拖动排序撞在一起。
        if (batch.Data is { } data)
        {
            var attemptedBase = toConnect
                .GroupBy(c => c.Id)
                .ToDictionary(g => g.Key, g => g.First().Base);
            var app = System.Windows.Application.Current;
            if (app is null)
            {
                AdoptNames(data);
                AdoptActiveLines(data, attemptedBase);
            }
            else
            {
                app.Dispatcher.Invoke(() =>
                {
                    AdoptNames(data);
                    AdoptActiveLines(data, attemptedBase);
                });
            }
        }

        if (!results.Any(r => r.Ok))
        {
            // 一个都没连上：提前交出去的那个句柄要先摘掉，不能再让页面拿到。
            Core = null;
            core.Dispose();
            var errors = results.Select(r => $"{r.Name}：{r.Error}");
            return (false, string.Join("；", errors));
        }

        Settings.Save();

        ConnectionChanged?.Invoke(this, EventArgs.Empty);

        var failed = results.Where(r => !r.Ok).ToList();
        return (true, failed.Count == 0
            ? null
            : "部分源不可用：" + string.Join("；", failed.Select(r => $"{r.Name}：{r.Error}")));
    }

    /// <summary>日志用的源描述：地址、账号和口令形态，绝不写口令原文。</summary>
    private static string DescribeSource(SourceConfig config)
    {
        var user = string.IsNullOrEmpty(config.Username) ? "<空>" : "\"" + config.Username + "\"";
        var pass = string.IsNullOrEmpty(config.Password) ? "<空>" : $"set({config.Password.Length})";
        var proxy = string.IsNullOrEmpty(config.Proxy) ? "-" : config.Proxy;
        // 地址掩码：老配置可能还有「用户名:密码@」内联在地址里（新配置存盘时
        // 已拆进账号密码字段），日志里密码段一律换 ***，用户名保留。
        var baseUrl = NetMount.MaskInlineCredentials(config.Base);
        return $"{config.Name} id={config.Id} kind={config.Kind} base={baseUrl} " +
               $"user={user} pass={pass} proxy={proxy}";
    }

    /// <summary>
    /// Emby / Jellyfin 没填名称时，核心登录后会从 `/System/Info/Public`
    /// 读服务器自己的名字，并随连接结果回报。这里把它写回配置：卡片和下次
    /// 启动都不用再显示「Emby」这个占位名。
    /// </summary>
    private static void AdoptNames(IEnumerable<SourceConnectDto> results)
    {
        var settings = Instance.Settings;
        foreach (var dto in results)
        {
            if (!dto.Ok || string.IsNullOrWhiteSpace(dto.Name))
            {
                continue;
            }

            var index = settings.Sources.FindIndex(s => s.Id == dto.Id);
            if (index < 0)
            {
                continue;
            }

            var current = settings.Sources[index];
            if (string.Equals(current.Name, dto.Name, StringComparison.Ordinal) ||
                !IsPlaceholderName(current))
            {
                continue;
            }

            settings.Sources[index] = current with { Name = dto.Name };
            Trace.Write($"source {current.Id} name -> {dto.Name}");
        }
    }

    /// <summary>
    /// 名字为空、或是产品名 / 表单占位符时，说明用户没真的给它取过名字。
    /// 口径要和核心里的 <c>has_placeholder_name</c> 一致，否则「清空名称后
    /// 拿不回服务器真名」：核心已经换成真名了，界面却认为用户取过名而丢弃。
    /// </summary>
    private static bool IsPlaceholderName(SourceConfig source)
    {
        var name = source.Name.Trim();
        if (name.Length == 0)
        {
            return true;
        }

        // 「飞牛影视」是旧默认名：从飞牛类型改成 Emby / Jellyfin 时会被带过来。
        if (name == "服务器" || name == "飞牛影视")
        {
            return true;
        }

        return (source.Kind == "emby" && name.Equals("Emby", StringComparison.OrdinalIgnoreCase))
            || (source.Kind == "jellyfin" && name.Equals("Jellyfin", StringComparison.OrdinalIgnoreCase))
            || (source.Kind == "plex" && name.Equals("Plex", StringComparison.OrdinalIgnoreCase));
    }

    /// <summary>核心回报了实际连上的线路时，把它写回设置（下次启动优先试它）。</summary>
    /// <param name="attemptedBase">这一轮开始时每个源的主线路；用户在这一轮里换过线路的源不再写回。</param>
    private static void AdoptActiveLines(IEnumerable<SourceConnectDto> results,
                                         IReadOnlyDictionary<string, string> attemptedBase)
    {
        var settings = Instance.Settings;
        foreach (var dto in results)
        {
            if (!dto.Ok || string.IsNullOrWhiteSpace(dto.Base))
            {
                continue;
            }

            var index = settings.Sources.FindIndex(s => s.Id == dto.Id);
            if (index < 0)
            {
                continue;
            }

            var current = settings.Sources[index];
            // 只有 HTTP 服务器源有线路：挂载类源的 Base 在连接时已经换成
            // 本地挂载点，绝不能把那个路径写回设置。
            if (current.Kind is not ("fnos" or "feiniu" or "emby" or "jellyfin" or "plex"))
            {
                continue;
            }

            // 这一轮开始之后用户手动切过线路（或改过地址）：旧轮次的结果不能
            // 把用户刚选的那条盖回去。
            if (!attemptedBase.TryGetValue(current.Id, out var attempted) ||
                !string.Equals(attempted, current.Base, StringComparison.Ordinal))
            {
                continue;
            }

            if (!current.AllLines.Contains(dto.Base))
            {
                continue;
            }

            if (string.Equals(current.Base, dto.Base, StringComparison.Ordinal))
            {
                continue;
            }

            settings.Sources[index] = current.WithActiveLine(dto.Base);
            // 日志同 DescribeSource 的口径：地址里的 userinfo 密码段掩掉。
            Trace.Write($"source {current.Name} 线路切到 {NetMount.MaskInlineCredentials(dto.Base)}");
        }
    }

    /// <summary>
    /// 手动切换某个源的线路：把选中的那条写回 `Base`，其余按原顺序留作备用。
    /// 只改设置，重连由调用方发起（页面要显示「正在切换线路…」，自检要在
    /// 第一轮连接还没结束时切）。返回 false 表示这条线路不能切。
    /// </summary>
    public bool SwitchLine(string id, string line)
    {
        var settings = Settings;
        var index = settings.Sources.FindIndex(s => s.Id == id);
        if (index < 0)
        {
            return false;
        }

        var source = settings.Sources[index];
        if (string.Equals(source.Base, line, StringComparison.Ordinal) ||
            !source.AllLines.Contains(line) ||
            source.Kind is not ("fnos" or "feiniu" or "emby" or "jellyfin" or "plex"))
        {
            return false;
        }

        settings.Sources[index] = source.WithActiveLine(line);
        settings.Save();
        return true;
    }

    /// <summary>启动时自动连一次。</summary>
    public Task<(bool Ok, string? Error)> ConnectSavedAsync()
    {
        if (IsConnected)
        {
            return Task.FromResult((true, (string?)null));
        }

        return ConnectAllAsync();
    }

    /// <summary>断开所有源（删除最后一个源时用）。</summary>
    public void Disconnect()
    {
        Core?.Dispose();
        Core = null;
        Connections = Array.Empty<SourceConnection>();
        ConnectionChanged?.Invoke(this, EventArgs.Empty);
    }
}
