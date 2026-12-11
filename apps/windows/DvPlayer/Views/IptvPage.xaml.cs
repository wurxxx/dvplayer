using System.Collections.ObjectModel;
using System.IO;
using System.Net.Http;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using DvPlayer.Dialogs;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 「直播」页：订阅配置中心 + 频道浏览。
///
/// 业务逻辑（M3U/TXT 解析、请求头、EPG、刷新、播放计划）全在 Rust core；
/// 这里只做 DTO → 行视图的映射，字段和文案与 macOS / Android 保持一致。
/// </summary>
public partial class IptvPage : Page
{
    private readonly IptvCore _core = new();
    private readonly DispatcherTimer _searchTimer = new() { Interval = TimeSpan.FromMilliseconds(280) };

    private IptvListDto? _list;
    private IptvChannelsDto? _channels;
    private string _activeId = "";
    private string _group = "";
    private string _query = "";
    private bool _favoritesOnly;
    private readonly Dictionary<string, List<IptvProgrammeDto>> _epg = new();
    private readonly Dictionary<string, long> _latency = new();
    private static readonly HttpClient LogoHttp = new() { Timeout = TimeSpan.FromSeconds(8) };
    /// <summary>台标上限：图标都是小图，2 MB 足够；超限直接放弃，
    /// 免得填错地址时把整盘带宽吃光。</summary>
    private const int MaxLogoBytes = 2 * 1024 * 1024;
    /// <summary>台标缓存（含「拉取失败」的 null 占位，避免反复重试坏地址）。
    /// LoadLogosAsync 在后台线程跑、可能被连续触发，访问必须加锁
    /// （普通 Dictionary 并发读写会直接损坏）。</summary>
    private static readonly Dictionary<string, BitmapImage?> LogoCache = new();
    private static readonly object LogoCacheGate = new();
    /// <summary>在途去重：同一 URL 共享一个下载任务。缓存要等下载完成才写入，
    /// 不去重的话连续触发的多批 LoadLogosAsync 会把同一台标并发重复下载
    /// （和 macOS 首屏台标风暴同一个问题）。</summary>
    private static readonly Dictionary<string, Task<BitmapImage?>> LogoInFlight = new();

    private static bool TryGetCachedLogo(string url, out BitmapImage? image)
    {
        lock (LogoCacheGate)
        {
            if (LogoCache.TryGetValue(url, out image))
            {
                return true;
            }
            image = null;
            return false;
        }
    }

    private static void RememberLogo(string url, BitmapImage? image)
    {
        lock (LogoCacheGate)
        {
            // 频道最多 5 万个，台标位图不能无限囤：超 512 整表清空重来
            // （和 Android 对齐）。
            if (LogoCache.Count > 512)
            {
                LogoCache.Clear();
            }
            LogoCache[url] = image;
        }
    }

    /// <summary>取（或创建）这个 URL 的下载任务：并发同 URL 共享一个，避免重复下载。</summary>
    private static Task<BitmapImage?> LoadLogoAsync(string url)
    {
        lock (LogoCacheGate)
        {
            // 缓存命中 / 在途判断 / 登记必须在同一把锁里完成：否则「查 miss →
            // 登记」之间别的调用刚好下载完写了缓存，这里又会发起一次重复下载。
            if (LogoCache.TryGetValue(url, out var cached))
            {
                return Task.FromResult(cached);
            }
            if (LogoInFlight.TryGetValue(url, out var running))
            {
                return running;
            }
            var task = DownloadLogoAsync(url);
            LogoInFlight[url] = task;
            return task;
        }
    }

    private static async Task<BitmapImage?> DownloadLogoAsync(string url)
    {
        // 诊断：记录失败发生在哪一步、已捕获多少字节（head 为前 16 字节 hex），
        // 「下载成功但不渲染」类问题靠它直接定位。
        byte[]? logoBytes = null;
        string logoStage = "get";
        try
        {
            // 限长读取：台标是图标，超过 2 MB 的一律当坏地址丢弃。
            using var response = await LogoHttp.GetAsync(url, HttpCompletionOption.ResponseHeadersRead);
            logoStage = "status";
            if (!response.IsSuccessStatusCode)
            {
                throw new HttpRequestException($"status {(int)response.StatusCode}");
            }

            if (response.Content.Headers.ContentLength > MaxLogoBytes)
            {
                throw new InvalidDataException("logo too large");
            }

            logoStage = "read";
            await using var body = await response.Content.ReadAsStreamAsync();
            // ReadBoundedAsync 是功能式 API：字节由返回值承载，不写调用方准备的流。
            var bytes = await LibraryCollagePolicy.ReadBoundedAsync(body, MaxLogoBytes, default);
            logoBytes = bytes;
            // 防回归守卫：0 字节说明捕获形状退回了「空流 + 丢返回值」，喂给 EndInit
            // 必抛 NotSupportedException；这里响亮失败，而不是静默显示占位图标。
            if (bytes.Length == 0)
            {
                throw new InvalidDataException("logo body is empty");
            }

            logoStage = "decode";
            using var stream = new MemoryStream(bytes);
            var image = new BitmapImage();
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.StreamSource = stream;
            logoStage = "EndInit";
            image.EndInit();
            logoStage = "freeze";
            image.Freeze();
            RememberLogo(url, image);
            return image;
        }
        catch (Exception error)
        {
            RememberLogo(url, null);
            Trace.Write("iptv logo fail " + error.GetType().Name);
            var head = logoBytes is null
                ? "none"
                : logoBytes.Length == 0
                    ? "empty"
                    : Convert.ToHexString(logoBytes.AsSpan(0, Math.Min(16, logoBytes.Length)));
            Trace.Write($"iptv logo diag stage={logoStage} url={url} bytes={(logoBytes?.Length ?? -1)} head={head}");
            Trace.Write("iptv logo exc " + error.ToString());
            return null;
        }
        finally
        {
            lock (LogoCacheGate)
            {
                LogoInFlight.Remove(url);
            }
        }
    }

    private string _epgLoadedFor = "";
    private bool _busy;
    private bool _dueChecked;

    // 编辑浮层
    private IptvSubscriptionDto? _editing;
    private bool _editingIsNew;

    public IptvPage()
    {
        InitializeComponent();
        _searchTimer.Tick += (_, _) =>
        {
            _searchTimer.Stop();
            _query = SearchBox.Text.Trim();
            _ = LoadChannelsAsync();
        };
        Loaded += async (_, _) =>
        {
            await ReloadAsync();
            if (_dueChecked)
            {
                return;
            }
            _dueChecked = true;
            try
            {
                var due = await Task.Run(_core.RefreshDue);
                if (due.Count > 0)
                {
                    await ReloadAsync();
                }
            }
            catch
            {
                // 自动刷新失败会在订阅卡片上显示 lastError。
            }
        };
    }

    // ── 数据 ────────────────────────────────────────────────────────────────

    private async Task ReloadAsync()
    {
        try
        {
            var list = await Task.Run(_core.List);
            _list = list;
            _activeId = list.ActiveId;
            RenderSubscriptions();
            await LoadChannelsAsync();
            StatusText.Text = "";
        }
        catch (Exception error)
        {
            StatusText.Text = "直播数据加载失败：" + error.Message;
        }
    }

    private void RenderSubscriptions()
    {
        if (_list is null)
        {
            return;
        }
        SubscriptionList.ItemsSource = _list.Subscriptions.Select(SubscriptionRow.From).ToList();

        var active = _list.Subscriptions.FirstOrDefault(s => s.Active) ?? _list.Subscriptions.FirstOrDefault();
        var hasChannels = active is { ChannelCount: > 0 };
        ChannelHeader.Visibility = hasChannels ? Visibility.Visible : Visibility.Collapsed;
        ChannelHost.Visibility = hasChannels ? Visibility.Visible : Visibility.Collapsed;
        GroupChips.Visibility = hasChannels && active is { HideGroups: false }
            ? Visibility.Visible : Visibility.Collapsed;
        if (active is not null)
        {
            ChannelCountText.Text = $"全部 {active.ChannelCount} 个";
        }

        if (_list.Subscriptions.Count == 0)
        {
            EmptyText.Text = "还没有直播订阅。点右上角「添加订阅」，支持 M3U / M3U8 与 TXT（分组用 ,#genre#）。";
            EmptyText.Visibility = Visibility.Visible;
        }
        else if (!hasChannels && active is not null)
        {
            EmptyText.Text = active.LastStatus == "error"
                ? $"订阅还没有频道：{active.LastError}"
                : "还没有频道。点订阅卡片上的「刷新」拉取一次。";
            EmptyText.Visibility = Visibility.Visible;
        }
        else
        {
            EmptyText.Visibility = Visibility.Collapsed;
        }
    }

    private async Task LoadChannelsAsync()
    {
        if (_list is null)
        {
            return;
        }
        var active = _list.Subscriptions.FirstOrDefault(s => s.Id == _activeId)
            ?? _list.Subscriptions.FirstOrDefault();
        if (active is null || active.ChannelCount == 0)
        {
            return;
        }
        _activeId = active.Id;
        try
        {
            var group = active.HideGroups ? "" : _group;
            var channels = await Task.Run(() => _core.Channels(_activeId, group, _query, _favoritesOnly));
            _channels = channels;
            RenderGroups(active, channels);
            RenderChannels(active, channels);
            if (_epgLoadedFor != _activeId)
            {
                _epgLoadedFor = _activeId;
                _ = LoadEpgAsync(active, channels);
            }
        }
        catch (Exception error)
        {
            StatusText.Text = "频道加载失败：" + error.Message;
        }
    }

    private void RenderGroups(IptvSubscriptionDto active, IptvChannelsDto channels)
    {
        var rows = new List<GroupRow> { new() { Text = "全部", Group = "", Selected = _group.Length == 0 } };
        rows.AddRange(channels.Groups.Select(group => new GroupRow
        {
            Text = $"{group.Name} {group.Count}",
            Group = group.Name,
            Selected = _group == group.Name,
        }));
        GroupChips.ItemsSource = rows;
        FavoriteIcon.Text = _favoritesOnly ? "\uE735" : "\uE734";
        FavoriteButton.Foreground = (System.Windows.Media.Brush)FindResource(
            _favoritesOnly ? "IptvOnAccentBrush" : "MutedBrush");
        FavoriteButton.Background = (System.Windows.Media.Brush)FindResource(
            _favoritesOnly ? "IptvAccentBrush" : "SurfaceBrush");
    }

    private void RenderChannels(IptvSubscriptionDto active, IptvChannelsDto channels)
    {
        var rows = channels.Channels.Select(channel => ChannelRow.From(channel, active, _epg, _latency)).ToList();
        ChannelList.ItemsSource = rows;
        if (!active.HideLogo)
        {
            _ = LoadLogosAsync(rows);
        }
        if (rows.Count == 0)
        {
            EmptyText.Text = _query.Length > 0 ? "没有匹配的频道。" : "这个分组没有频道。";
            EmptyText.Visibility = Visibility.Visible;
            ChannelHost.Visibility = Visibility.Collapsed;
        }
        else
        {
            EmptyText.Visibility = Visibility.Collapsed;
            ChannelHost.Visibility = Visibility.Visible;
        }
    }

    /// <summary>
    /// WPF 的 BitmapImage 在 Windows 上不能直接读 http URI（EndInit 报
    /// 0x80070078），所以台标统一走 HttpClient 取字节再解码。
    /// </summary>
    private async Task LoadLogosAsync(List<ChannelRow> rows)
    {
        var pending = rows.Where(row => row.Logo is null && row.LogoUrl is { Length: > 0 }).ToList();
        if (pending.Count == 0)
        {
            return;
        }

        var loaded = await Task.Run(async () =>
        {
            var results = new List<(ChannelRow Row, BitmapImage? Image)>();
            foreach (var row in pending)
            {
                if (TryGetCachedLogo(row.LogoUrl!, out var cached))
                {
                    results.Add((row, cached));
                    continue;
                }
                // 在途去重：同 URL 已有下载在跑就等它的结果，不再发起第二次。
                results.Add((row, await LoadLogoAsync(row.LogoUrl!)));
            }
            return results;
        });

        if (loaded.Count == 0)
        {
            return;
        }
        foreach (var (row, image) in loaded)
        {
            row.Logo = image;
        }
        ChannelList.Items.Refresh();
    }

    private async Task LoadEpgAsync(IptvSubscriptionDto active, IptvChannelsDto channels)
    {
        if (active.HidePreview || channels.Channels.Count == 0)
        {
            return;
        }
        try
        {
            var ids = channels.Channels.Take(50).Select(c => c.Id).ToList();
            var epg = await Task.Run(() => _core.Epg(active.Id, ids));
            if (epg.Channels.Count > 0)
            {
                foreach (var pair in epg.Channels)
                {
                    _epg[pair.Key] = pair.Value;
                }
                RenderChannels(active, channels);
            }
        }
        catch
        {
            // 节目单失败不影响频道列表。
        }

        if (active.HideLatency)
        {
            return;
        }
        try
        {
            var ids = channels.Channels.Take(24).Select(c => c.Id).ToList();
            var result = await Task.Run(() => _core.Probe(active.Id, ids));
            foreach (var pair in result)
            {
                _latency[pair.Key] = pair.Value;
            }
            RenderChannels(active, channels);
        }
        catch
        {
            // 测速失败只是不显示延迟。
        }
    }

    private async Task RefreshAsync(IptvSubscriptionDto sub)
    {
        if (_busy)
        {
            return;
        }
        _busy = true;
        StatusText.Text = $"正在刷新「{sub.Name}」…";
        try
        {
            await Task.Run(() => _core.Refresh(sub.Id));
            _epg.Clear();
            _latency.Clear();
            _epgLoadedFor = "";
            await ReloadAsync();
            StatusText.Text = $"已刷新「{sub.Name}」";
        }
        catch (Exception error)
        {
            await ReloadAsync();
            StatusText.Text = $"刷新失败：{error.Message}";
        }
        finally
        {
            _busy = false;
        }
    }

    // ── 卡片 / 频道事件 ─────────────────────────────────────────────────────

    private async void OnActivateClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string id)
        {
            return;
        }
        try
        {
            await Task.Run(() => _core.Activate(id));
            _activeId = id;
            _group = "";
            _query = "";
            SearchBox.Text = "";
            _favoritesOnly = false;
            _epg.Clear();
            _latency.Clear();
            _epgLoadedFor = "";
            await ReloadAsync();
        }
        catch (Exception error)
        {
            StatusText.Text = "切换失败：" + error.Message;
        }
    }

    private async void OnRefreshClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is string id &&
            _list?.Subscriptions.FirstOrDefault(s => s.Id == id) is { } sub)
        {
            await RefreshAsync(sub);
        }
    }

    private void OnEditClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is string id &&
            _list?.Subscriptions.FirstOrDefault(s => s.Id == id) is { } sub)
        {
            ShowEditor(sub, isNew: false);
        }
    }

    private async void OnDeleteClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string id ||
            _list?.Subscriptions.FirstOrDefault(s => s.Id == id) is not { } sub)
        {
            return;
        }
        if (!ConfirmDialog.Ask(Window.GetWindow(this), "删除订阅",
                $"删除订阅「{sub.Name}」？\n频道缓存和收藏会一起移除。", "删除"))
        {
            return;
        }
        try
        {
            await Task.Run(() => _core.Remove(id));
            await ReloadAsync();
        }
        catch (Exception error)
        {
            StatusText.Text = "删除失败：" + error.Message;
        }
    }

    private void OnGroupClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string group)
        {
            return;
        }
        _group = group;
        _ = LoadChannelsAsync();
    }

    private void OnFavoritesClick(object sender, RoutedEventArgs e)
    {
        _favoritesOnly = !_favoritesOnly;
        _ = LoadChannelsAsync();
    }

    private void OnSearchChanged(object sender, TextChangedEventArgs e)
    {
        _searchTimer.Stop();
        _searchTimer.Start();
    }

    private async void OnFavoriteClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string id ||
            _channels?.Channels.FirstOrDefault(c => c.Id == id) is not { } channel)
        {
            return;
        }
        try
        {
            await Task.Run(() => _core.Favorite(_activeId, id, !channel.Favorite));
            await ReloadAsync();
        }
        catch (Exception error)
        {
            StatusText.Text = "收藏失败：" + error.Message;
        }
    }

    private async void OnPlayClick(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is string id)
        {
            await PlayAsync(id);
        }
    }

    private async void OnChannelClick(object sender, MouseButtonEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is string id)
        {
            await PlayAsync(id);
        }
    }

    private async Task PlayAsync(string channelId) => await OpenPlayAsync(channelId);

    /// <summary>截图巡检：按频道名（或第一条）打开播放窗并返回它。</summary>
    public async Task<PlayWindow?> PlayForShotAsync(string wanted)
    {
        if (_channels is null)
        {
            await ReloadAsync();
        }
        var channel = _channels?.Channels.FirstOrDefault(c =>
                c.Name.Contains(wanted, StringComparison.OrdinalIgnoreCase))
            ?? _channels?.Channels.FirstOrDefault();
        return channel is null ? null : await OpenPlayAsync(channel.Id);
    }

    private async Task<PlayWindow?> OpenPlayAsync(string channelId)
    {
        try
        {
            var plan = await Task.Run(() => _core.Play(_activeId, channelId));
            var headers = plan.Headers.Select(h => new HttpHeaderDto(h.Name, h.Value)).ToList();
            var source = new PlaySourceDto(
                "live:" + channelId,
                plan.Title,
                plan.Url,
                headers,
                true,
                false,
                string.Empty,
                null,
                null,
                null,
                0L,
                0L,
                null,
                null,
                null,
                null,
                false,
                null,
                null,
                new List<AudioTrackDto>(),
                new List<SubtitleTrackDto>(),
                // 订阅配的代理必须带给播放窗：直播流在代理后面的源（地区限制 /
                // 内网源）不带代理就完全连不上。mac playLive / Android live_proxy
                // 都传了，Windows 之前漏了。
                string.IsNullOrEmpty(plan.Proxy) ? null : plan.Proxy);
            return PlayWindow.OpenLive(Window.GetWindow(this), source);
        }
        catch (Exception error)
        {
            StatusText.Text = "播放失败：" + error.Message;
            return null;
        }
    }

    // ── 编辑浮层 ────────────────────────────────────────────────────────────

    private static readonly int[] Intervals = { 15, 30, 60, 180, 360, 720, 1440, 2880, 10080 };

    private void ShowEditor(IptvSubscriptionDto sub, bool isNew)
    {
        _editing = sub;
        _editingIsNew = isNew;
        EditorTitle.Text = isNew ? "添加订阅" : "修改配置";
        UrlBox.Text = sub.Url;
        NameBox.Text = sub.Name;
        EpgBox.Text = sub.EpgUrl;
        UserAgentBox.Text = sub.UserAgent;
        RefererBox.Text = sub.Referer;
        HeadersBox.Text = sub.Headers;
        ProxyBox.Text = sub.Proxy;
        AutoRefreshSwitch.IsChecked = sub.AutoRefresh;
        HidePreviewSwitch.IsChecked = sub.HidePreview;
        HideLatencySwitch.IsChecked = sub.HideLatency;
        HideLogoToggle.IsChecked = sub.HideLogo;
        HideGroupsSwitch.IsChecked = sub.HideGroups;
        HeadersForSourceSwitch.IsChecked = sub.HeadersForSource;
        IntervalRow.Visibility = sub.AutoRefresh ? Visibility.Visible : Visibility.Collapsed;

        var options = Intervals.Append(sub.RefreshMinutes).Distinct().OrderBy(m => m)
            .Select(m => new RefreshOption { Minutes = m, Label = IptvFormat.RefreshLabel(m) })
            .ToList();
        IntervalCombo.ItemsSource = options;
        IntervalCombo.SelectedItem = options.FirstOrDefault(o => o.Minutes == sub.RefreshMinutes);
        EditorError.Visibility = Visibility.Collapsed;
        EditorScroll.ScrollToTop();
        EditorOverlay.Visibility = Visibility.Visible;
    }

    /// <summary>直播页的「添加」直接展开订阅表单，不再弹通用类型框。</summary>
    private void OnAddClick(object sender, RoutedEventArgs e) => ShowAddForm();

    /// <summary>展开新增订阅表单。</summary>
    public void ShowAddForm() =>
        ShowEditor(new IptvSubscriptionDto
        {
            AutoRefresh = true,
            RefreshMinutes = 24 * 60,
        }, isNew: true);

    private void OnEditorCloseClick(object sender, RoutedEventArgs e) =>
        EditorOverlay.Visibility = Visibility.Collapsed;

    private void OnAutoRefreshChanged(object sender, RoutedEventArgs e)
    {
        if (IntervalRow is not null)
        {
            IntervalRow.Visibility = AutoRefreshSwitch.IsChecked == true
                ? Visibility.Visible : Visibility.Collapsed;
        }
    }

    private void OnIntervalChanged(object sender, SelectionChangedEventArgs e)
    {
        // 选项本身就是分钟数，保存时读 SelectedItem。
    }

    private async void OnSaveClick(object sender, RoutedEventArgs e) => await SaveEditorAsync(refresh: false);

    private async void OnSaveRefreshClick(object sender, RoutedEventArgs e) => await SaveEditorAsync(refresh: true);

    private async Task SaveEditorAsync(bool refresh)
    {
        if (_editing is null)
        {
            return;
        }
        var url = UrlBox.Text.Trim();
        if (url.Length == 0)
        {
            ShowEditorError("请填写配置链接。");
            return;
        }
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) ||
            (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps))
        {
            ShowEditorError("配置链接必须是 HTTP(S) 地址。");
            return;
        }
        var draft = new IptvSubscriptionDto
        {
            Id = _editing.Id,
            Name = NameBox.Text.Trim(),
            Url = url,
            EpgUrl = EpgBox.Text.Trim(),
            UserAgent = UserAgentBox.Text.Trim(),
            Referer = RefererBox.Text.Trim(),
            Headers = HeadersBox.Text,
            Proxy = ProxyBox.Text.Trim(),
            HeadersForSource = HeadersForSourceSwitch.IsChecked == true,
            AutoRefresh = AutoRefreshSwitch.IsChecked == true,
            RefreshMinutes = (IntervalCombo.SelectedItem as RefreshOption)?.Minutes ?? 24 * 60,
            HidePreview = HidePreviewSwitch.IsChecked == true,
            HideLatency = HideLatencySwitch.IsChecked == true,
            HideLogo = HideLogoToggle.IsChecked == true,
            HideGroups = HideGroupsSwitch.IsChecked == true,
        };
        SaveButton.IsEnabled = false;
        SaveRefreshButton.IsEnabled = false;
        try
        {
            var saved = await Task.Run(() => _core.Save(draft));
            EditorOverlay.Visibility = Visibility.Collapsed;
            if (refresh)
            {
                await RefreshAsync(saved);
            }
            else
            {
                await ReloadAsync();
            }
        }
        catch (Exception error)
        {
            ShowEditorError(error.Message);
        }
        finally
        {
            SaveButton.IsEnabled = true;
            SaveRefreshButton.IsEnabled = true;
        }
    }

    private void ShowEditorError(string message)
    {
        EditorError.Text = message;
        EditorError.Visibility = Visibility.Visible;
    }

    // ── 全局默认节目单 ─────────────────────────────────────────────────────

    private void OnGlobalEpgClick(object sender, RoutedEventArgs e)
    {
        GlobalEpgBox.Text = _list?.GlobalEpgUrl ?? "";
        GlobalEpgOverlay.Visibility = Visibility.Visible;
    }

    private void OnGlobalEpgCancel(object sender, RoutedEventArgs e) =>
        GlobalEpgOverlay.Visibility = Visibility.Collapsed;

    private async void OnGlobalEpgSave(object sender, RoutedEventArgs e)
    {
        try
        {
            var url = GlobalEpgBox.Text.Trim();
            await Task.Run(() => _core.SetGlobalEpg(url));
            GlobalEpgOverlay.Visibility = Visibility.Collapsed;
            await ReloadAsync();
        }
        catch (Exception error)
        {
            StatusText.Text = "保存失败：" + error.Message;
        }
    }

    // ── 截图自检 ────────────────────────────────────────────────────────────

    /// <summary>截图巡检：收起编辑浮层。</summary>
    public void CloseEditorForShot() => EditorOverlay.Visibility = Visibility.Collapsed;

    /// <summary>截图巡检：打开编辑浮层；`advanced` 再滚到高级设置。</summary>
    public void OpenEditorForShot(string spec)
    {
        var sub = _list?.Subscriptions.FirstOrDefault();
        if (sub is null)
        {
            return;
        }
        ShowEditor(sub, isNew: false);
        if (spec == "advanced")
        {
            Dispatcher.BeginInvoke(() =>
            {
                EditorScroll.UpdateLayout();
                var position = AdvancedSection.TranslatePoint(new Point(0, 0), EditorScroll);
                EditorScroll.ScrollToVerticalOffset(EditorScroll.VerticalOffset + position.Y - 10);
            }, DispatcherPriority.Loaded);
        }
    }
}

// ── 行视图（绑定用） ────────────────────────────────────────────────────────

public sealed class SubscriptionRow
{
    public string Id { get; init; } = "";
    public string Name { get; init; } = "";
    public string UrlMasked { get; init; } = "";
    public string RefreshText { get; init; } = "";
    public string ErrorText { get; init; } = "";
    /// <summary>是否当前使用的订阅。XAML 的强调描边 DataTrigger 绑的就是它——
    /// 之前只有 ActiveVisibility，描边触发器一直静默失效。</summary>
    public bool Active { get; init; }
    public Visibility ActiveVisibility { get; init; }
    public Visibility UseVisibility { get; init; }
    public Visibility ErrorVisibility { get; init; }
    public List<TagChip> Tags { get; init; } = new();

    public static SubscriptionRow From(IptvSubscriptionDto sub)
    {
        var tags = new List<TagChip>();
        if (sub.AutoRefresh)
        {
            tags.Add(new TagChip { Text = IptvFormat.RefreshLabel(sub.RefreshMinutes) });
        }
        if (sub.EpgUrl.Length > 0 || sub.TvgUrl.Length > 0)
        {
            tags.Add(new TagChip { Text = "EPG" });
        }
        tags.Add(new TagChip { Text = $"{sub.ChannelCount} 个频道" });
        tags.Add(new TagChip { Text = $"{sub.GroupCount} 个分组" });

        var refresh = $"最近刷新 {IptvFormat.TimeLabel(sub.LastRefreshMs)}";
        if (sub.FavoriteCount > 0)
        {
            refresh += $" · 收藏 {sub.FavoriteCount}";
        }

        return new SubscriptionRow
        {
            Id = sub.Id,
            Name = sub.Name.Length == 0 ? "直播订阅" : sub.Name,
            UrlMasked = sub.UrlMasked,
            RefreshText = refresh,
            ErrorText = sub.LastStatus == "error" ? sub.LastError : "",
            Active = sub.Active,
            ActiveVisibility = sub.Active ? Visibility.Visible : Visibility.Collapsed,
            UseVisibility = sub.Active ? Visibility.Collapsed : Visibility.Visible,
            ErrorVisibility = sub.LastStatus == "error" && sub.LastError.Length > 0
                ? Visibility.Visible : Visibility.Collapsed,
            Tags = tags,
        };
    }
}

public sealed class TagChip
{
    public string Text { get; init; } = "";
    public bool Accent { get; init; }
}

public sealed class GroupRow
{
    public string Text { get; init; } = "";
    public string Group { get; init; } = "";
    public bool Selected { get; init; }
}

public sealed class RefreshOption
{
    public int Minutes { get; init; }
    public string Label { get; init; } = "";
}

public sealed class ChannelRow : System.ComponentModel.INotifyPropertyChanged
{
    private BitmapImage? _logo;
    public event System.ComponentModel.PropertyChangedEventHandler? PropertyChanged;
    public string Id { get; init; } = "";
    public string Name { get; init; } = "";
    public string Number { get; init; } = "";
    public string Group { get; init; } = "";
    public Visibility GroupVisibility { get; init; }
    public string ProgramText { get; init; } = "";
    public Visibility ProgramVisibility { get; init; }
    public string LatencyText { get; init; } = "";
    public string LatencyKind { get; init; } = "";
    public Visibility LatencyVisibility { get; init; }
    public string FavoriteGlyph { get; init; } = "\uE734";
    public string? LogoUrl { get; init; }
    public BitmapImage? Logo
    {
        get => _logo;
        set
        {
            if (ReferenceEquals(_logo, value)) return;
            _logo = value;
            PropertyChanged?.Invoke(this, new System.ComponentModel.PropertyChangedEventArgs(nameof(Logo)));
        }
    }

    public static ChannelRow From(
        IptvChannelDto channel,
        IptvSubscriptionDto active,
        Dictionary<string, List<IptvProgrammeDto>> epg,
        Dictionary<string, long> latency)
    {
        var program = "";
        var hasProgram = false;
        if (!active.HidePreview && epg.TryGetValue(channel.Id, out var items) && items.Count > 0)
        {
            var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var current = items.LastOrDefault(p =>
            {
                var end = p.EndMs ?? p.StartMs + 3_600_000;
                return p.StartMs <= now && end > now;
            });
            if (current is not null)
            {
                var end = current.EndMs is { } stop ? IptvFormat.Clock(stop) : "";
                program = end.Length > 0
                    ? $"正在播：{current.Title}  {IptvFormat.Clock(current.StartMs)}–{end}"
                    : $"正在播：{current.Title}";
                hasProgram = true;
            }
            else if (items.FirstOrDefault(p => p.StartMs > now) is { } next)
            {
                program = $"下一档：{next.Title}  {IptvFormat.Clock(next.StartMs)}";
                hasProgram = true;
            }
        }

        var latencyText = "";
        var latencyKind = "";
        var hasLatency = false;
        if (!active.HideLatency && latency.TryGetValue(channel.Id, out var ms))
        {
            latencyText = $"{ms} ms";
            latencyKind = ms < 200 ? "fast" : ms >= 600 ? "slow" : "";
            hasLatency = true;
        }

        var logoUrl = !active.HideLogo && !string.IsNullOrWhiteSpace(channel.Logo)
            ? channel.Logo
            : null;

        return new ChannelRow
        {
            Id = channel.Id,
            Name = channel.Name,
            Number = channel.Number ?? "",
            Group = channel.Groups.FirstOrDefault() ?? "",
            GroupVisibility = !active.HideGroups && channel.Groups.Count > 0
                ? Visibility.Visible : Visibility.Collapsed,
            ProgramText = program,
            ProgramVisibility = hasProgram ? Visibility.Visible : Visibility.Collapsed,
            LatencyText = latencyText,
            LatencyKind = latencyKind,
            LatencyVisibility = hasLatency ? Visibility.Visible : Visibility.Collapsed,
            FavoriteGlyph = channel.Favorite ? "\uE735" : "\uE734",
            LogoUrl = logoUrl,
        };
    }
}

public static class IptvFormat
{
    public static string RefreshLabel(int minutes)
    {
        if (minutes % (24 * 60) == 0)
        {
            return $"每 {minutes / (24 * 60)} 天";
        }
        if (minutes % 60 == 0)
        {
            return $"每 {minutes / 60} 小时";
        }
        return $"每 {minutes} 分钟";
    }

    public static string TimeLabel(long ms)
    {
        if (ms <= 0)
        {
            return "从未刷新";
        }
        return DateTimeOffset.FromUnixTimeMilliseconds(ms).ToLocalTime().ToString("MM-dd HH:mm");
    }

    public static string Clock(long ms)
    {
        var local = DateTimeOffset.FromUnixTimeMilliseconds(ms).ToLocalTime();
        return local.Date == DateTimeOffset.Now.Date
            ? local.ToString("HH:mm")
            : local.ToString("MM-dd HH:mm");
    }
}
