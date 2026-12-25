using System.ComponentModel;
using System.Globalization;
using System.IO;
using System.Runtime.CompilerServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 自定义直播源：顶部分组、左侧频道、右侧当前直播与接下来节目。
/// 直播播放频道条目，回看播放节目单指定的播放单元。
/// </summary>
public partial class CustomLivePage : Page
{
    private static readonly SolidColorBrush[] BadgePalette =
    {
        new(Color.FromRgb(45, 123, 228)),
        new(Color.FromRgb(242, 107, 56)),
        new(Color.FromRgb(212, 60, 76)),
        new(Color.FromRgb(166, 83, 214)),
        new(Color.FromRgb(31, 160, 150)),
        new(Color.FromRgb(204, 130, 35)),
        new(Color.FromRgb(81, 116, 232)),
        new(Color.FromRgb(18, 151, 165)),
    };

    private readonly SemaphoreSlim _prefetchSlots = new(3, 3);
    private readonly Dictionary<string, BitmapSource?> _logoCache = new(StringComparer.Ordinal);
    private readonly Dictionary<string, string> _subtitleCache = new(StringComparer.Ordinal);
    private string _sourceId;
    private List<MediaLibraryDto> _liveLibraries = new();
    private List<MediaLibraryDto> _groups = new();
    private List<MediaItemDto> _channels = new();
    private List<LiveProgrammeDto> _programmes = new();
    private List<LiveProgrammeDto> _upcoming = new();
    private MediaLibraryDto? _group;
    private MediaItemDto? _channel;
    private string _channelSearch = string.Empty;
    private bool _loadingSources;
    private bool _showAllUpcoming;
    private long _loadVersion;
    private long _programmeVersion;

    public CustomLivePage(string sourceId)
    {
        _sourceId = sourceId;
        InitializeComponent();
        Loaded += OnLoaded;
    }

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        var core = AppServices.Instance.Core;
        if (core is null || !core.IsValid)
        {
            StatusText.Text = "媒体源尚未连接。";
            return;
        }

        var result = await Task.Run(core.Libraries);
        if (!result.Ok)
        {
            StatusText.Text = "读取直播来源失败：" + result.Error;
            return;
        }

        _liveLibraries = result.Data!
            .Where(library => string.Equals(library.Category, "live", StringComparison.OrdinalIgnoreCase))
            .OrderBy(library => library.Title, StringComparer.CurrentCultureIgnoreCase)
            .ToList();
        var sourceIds = _liveLibraries.Select(item => item.SourceId).Distinct().ToList();
        if (!sourceIds.Contains(_sourceId))
        {
            StatusText.Text = "当前来源没有直播频道。";
            return;
        }

        _loadingSources = true;
        SourceCombo.ItemsSource = sourceIds
            .Select(id => new SourceOption(
                id,
                AppServices.Instance.Settings.Sources.FirstOrDefault(source => source.Id == id)?.Name
                ?? AppServices.Instance.Connections.FirstOrDefault(source => source.Id == id)?.Name
                ?? "直播来源"))
            .ToList();
        SourceCombo.SelectedItem = SourceCombo.Items.Cast<SourceOption>().FirstOrDefault(option => option.Id == _sourceId);
        _loadingSources = false;
        await LoadGroupsAsync();
    }


    private async void OnSourceSelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loadingSources || SourceCombo.SelectedItem is not SourceOption option)
        {
            return;
        }

        if (option.Id == _sourceId)
        {
            return;
        }

        _sourceId = option.Id;
        await LoadGroupsAsync();
    }

    private async Task LoadGroupsAsync()
    {
        ++_loadVersion;
        ++_programmeVersion;
        _groups = _liveLibraries.Where(library => library.SourceId == _sourceId).ToList();
        GroupsHost.Children.Clear();
        GroupsHost.Visibility = _groups.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        if (_groups.Count == 0)
        {
            _group = null;
            _channels = new();
            _programmes = new();
            _upcoming = new();
            ChannelsHost.ItemsSource = null;
            ClearSchedule();
            ResetNow("请选择频道", "");
            ClearHero();
            WatchLiveButton.IsEnabled = false;
            StatusText.Text = "当前来源没有直播频道。";
            return;
        }

        _group = _groups[0];
        var prefix = ((SourceOption)SourceCombo.SelectedItem).Name + " · ";
        foreach (var group in _groups)
        {
            var label = group.Title.StartsWith(prefix, StringComparison.Ordinal) && group.Title.Length > prefix.Length
                ? group.Title[prefix.Length..] : group.Title;
            var button = new RadioButton
            {
                Style = (Style)FindResource("SegmentItem"),
                Content = new TextBlock { Text = label, MaxWidth = 200, TextTrimming = TextTrimming.CharacterEllipsis },
                ToolTip = group.Title,
                IsChecked = group == _group,
                Margin = new Thickness(0, 0, 4, 4),
            };
            button.Checked += async (_, _) =>
            {
                if (_group == group) return;
                _group = group;
                await LoadChannelsAsync();
            };
            GroupsHost.Children.Add(button);
        }

        await LoadChannelsAsync();
    }

    private async Task LoadChannelsAsync()
    {
        if (_group is null)
        {
            return;
        }

        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var version = ++_loadVersion;
        ++_programmeVersion;
        var groupId = _group.Id;
        var previousId = _channel?.Id;
        _channel = null;
        _channels = new();
        _programmes = new();
        _upcoming = new();
        ChannelsHost.ItemsSource = null;
        ChannelHint.Visibility = Visibility.Collapsed;
        ResetNow("请选择频道", "");
        ClearHero();
        WatchLiveButton.IsEnabled = false;
        ClearSchedule();
        StatusText.Text = "正在加载频道…";
        var result = await Task.Run(() => core.Items(groupId, 1, 200, new ListQuery()));
        if (version != _loadVersion)
        {
            return;
        }

        if (!result.Ok)
        {
            StatusText.Text = "加载频道失败：" + result.Error;
            return;
        }

        _channels = result.Data!.Items;
        StatusText.Text = string.Empty;
        var rows = RenderChannels(previousId);
        if (rows.Count == 0)
        {
            return;
        }

        _ = PrefetchChannelMetaAsync(version, rows);
    }

    private List<ChannelRow> RenderChannels(string? selectId)
    {
        var filter = _channelSearch.Trim();
        var visible = string.IsNullOrEmpty(filter)
            ? _channels
            : _channels.Where(item =>
                item.Title.Contains(filter, StringComparison.CurrentCultureIgnoreCase) ||
                (_subtitleCache.TryGetValue(item.Id, out var subtitle) &&
                 subtitle.Contains(filter, StringComparison.CurrentCultureIgnoreCase))).ToList();
        var rows = visible.Select(CreateRow).ToList();
        ChannelsHost.ItemsSource = rows;
        var selected = !string.IsNullOrEmpty(selectId)
            ? rows.FirstOrDefault(row => row.Item.Id == selectId)
            : null;
        ChannelsHost.SelectedItem = selected ?? rows.FirstOrDefault();
        ChannelHint.Text = string.IsNullOrEmpty(filter) ? "这个分组还没有频道。" : "没有匹配的频道。";
        ChannelHint.Visibility = rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        return rows;
    }

    private ChannelRow CreateRow(MediaItemDto item)
    {
        var row = new ChannelRow(item, BadgePalette[StableColor(item.Title) % BadgePalette.Length])
        {
            IsCurrent = _channel?.Id == item.Id,
        };
        if (_logoCache.TryGetValue(item.Id, out var logo))
        {
            row.Logo = logo;
        }
        if (_subtitleCache.TryGetValue(item.Id, out var subtitle))
        {
            row.CurrentProgram = subtitle;
        }
        return row;
    }

    private const string PlaceholderChannelLogo = "7kv0qw0c3af3x";

    private static bool IsUsefulChannelLogo(string? path) =>
        !string.IsNullOrWhiteSpace(path) && !path.Contains(PlaceholderChannelLogo, StringComparison.OrdinalIgnoreCase);

    private static string DisplayTitle(string? title)
    {
        var value = title ?? string.Empty;
        return value.Any(ch => ch >= '\u3400' && ch <= '\u9fff') ? value.Replace(':', '：') : value;
    }

    private static string BadgeLabel(string? title)
    {
        var value = (title ?? string.Empty).Trim();
        var prefix = value.TakeWhile(char.IsAsciiLetter).Count();
        if (prefix > 0)
        {
            var suffix = value.AsSpan(prefix).TrimStart();
            if (!suffix.IsEmpty && char.IsAsciiDigit(suffix[0]))
            {
                var length = 1;
                while (length < Math.Min(3, suffix.Length) &&
                       (char.IsAsciiLetterOrDigit(suffix[length]) || suffix[length] == '+')) length++;
                return (value[..1] + suffix[..length].ToString()).ToUpperInvariant();
            }
            return value[..Math.Min(prefix, 4)].ToUpperInvariant();
        }
        var cjk = new string(value.TakeWhile(ch => ch >= '\u3400' && ch <= '\u9fff').Take(2).ToArray());
        if (cjk.Length > 0) return cjk;
        return value.Length <= 2 ? value.ToUpperInvariant() : value[..2].ToUpperInvariant();
    }

    private static int StableColor(string value)
    {
        var hash = 0;
        foreach (var ch in value) hash = ((hash * 31) + ch) & 0x7fffffff;
        return hash;
    }

    private void OnChannelSearchChanged(object sender, TextChangedEventArgs e)
    {
        _channelSearch = ChannelSearchBox.Text;
        RenderChannels(_channel?.Id);
    }

    private async Task PrefetchChannelMetaAsync(long version, List<ChannelRow> rows)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var targets = rows.Take(18).ToList();
        var tasks = targets.Select(async row =>
        {
            await _prefetchSlots.WaitAsync();
            try
            {
                if (version != _loadVersion)
                {
                    return;
                }

                if (!_logoCache.ContainsKey(row.Item.Id) && IsUsefulChannelLogo(row.Item.PosterPath))
                {
                    var bitmap = await PosterLoader.LoadAsync(row.Item.PosterPath, 96);
                    if (version != _loadVersion) return;
                    _logoCache[row.Item.Id] = bitmap;
                    row.Logo = bitmap;
                }

                if (row.IsCurrent || _subtitleCache.ContainsKey(row.Item.Id))
                {
                    return;
                }

                var result = await Task.Run(() => core.LiveProgrammes(row.Item.Id, false));
                if (version != _loadVersion || !result.Ok)
                {
                    return;
                }

                var current = LiveProgrammeDto.Current(result.Data!, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                var subtitle = DisplayTitle(current?.Title);
                _subtitleCache[row.Item.Id] = subtitle;
                row.CurrentProgram = subtitle;
            }
            catch (Exception ex) when (ex is InvalidOperationException or IOException or System.Net.Http.HttpRequestException)
            {
                // 海报或频道副标题失败时保留频道行，不影响直播播放。
            }
            finally
            {
                _prefetchSlots.Release();
            }
        });
        await Task.WhenAll(tasks);
    }

    private void ClearSchedule()
    {
        ProgrammesHost.Children.Clear();
        UpcomingSection.Visibility = Visibility.Collapsed;
        CatchupHost.Children.Clear();
        CatchupSection.Visibility = Visibility.Collapsed;
    }

    private async void OnChannelChanged(object sender, SelectionChangedEventArgs e)
    {
        if (ChannelsHost.SelectedItem is not ChannelRow row)
        {
            return;
        }

        foreach (var item in ChannelsHost.Items.OfType<ChannelRow>())
        {
            item.IsCurrent = ReferenceEquals(item, row);
        }

        if (row.Item == _channel)
        {
            return;
        }

        _channel = row.Item;
        _programmes = new();
        _upcoming = new();
        _showAllUpcoming = false;
        WatchLiveButton.IsEnabled = true;
        ClearSchedule();
        ResetNow(_channel.Title, "正在读取节目单…");
        NowBadgeText.Text = BadgeText(_channel);
        ClearHero();
        await LoadProgrammesAsync();
    }

    private async Task LoadProgrammesAsync()
    {
        var core = AppServices.Instance.Core;
        var channel = _channel;
        if (core is null || channel is null)
        {
            return;
        }

        var loadVersion = _loadVersion;
        var version = ++_programmeVersion;
        var result = await Task.Run(() => core.LiveProgrammes(channel.Id, false));
        if (version != _programmeVersion || loadVersion != _loadVersion || _channel?.Id != channel.Id)
        {
            return;
        }

        if (!result.Ok)
        {
            _programmes = new();
            _upcoming = new();
            RenderProgrammes();
            StatusText.Text = string.Empty;
            return;
        }

        _programmes = result.Data!.OrderBy(programme => programme.StartMs).ToList();
        _showAllUpcoming = false;
        RenderProgrammes();
        StatusText.Text = string.Empty;
    }

    private void RenderProgrammes()
    {
        ClearSchedule();
        var channel = _channel;
        if (channel is null)
        {
            return;
        }

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var current = LiveProgrammeDto.Current(_programmes, nowMs);

        NowBadgeText.Text = BadgeText(channel);
        if (current is not null)
        {
            NowTitle.Text = DisplayTitle(current.Title);
            NowSubtitle.Text = channel.Title + " · " + TimeRange(current);
            if (current.EndMs is { } endMs && endMs > current.StartMs)
            {
                var total = Math.Max(1L, endMs - current.StartMs);
                NowProgress.Visibility = Visibility.Visible;
                NowProgress.Value = Math.Clamp((double)(nowMs - current.StartMs) / total * 100, 0, 100);
                NowElapsed.Text = "已播 " + Math.Max(0, (nowMs - current.StartMs) / 60000).ToString(CultureInfo.CurrentCulture) + " 分钟";
                NowRemaining.Text = "剩余 " + Math.Max(1, (int)Math.Ceiling((endMs - nowMs) / 60000.0)).ToString(CultureInfo.CurrentCulture) + " 分钟";
            }
            else
            {
                NowProgress.Visibility = Visibility.Collapsed;
                NowElapsed.Text = string.Empty;
                NowRemaining.Text = string.Empty;
            }

            if (ChannelsHost.Items.OfType<ChannelRow>().FirstOrDefault(row => row.Item.Id == channel.Id) is { } activeRow)
            {
                _subtitleCache[channel.Id] = DisplayTitle(current.Title);
                activeRow.CurrentProgram = current.Title;
            }
            LoadHeroAsync(current.PosterPath ?? (IsUsefulChannelLogo(channel.PosterPath) ? channel.PosterPath : null), _loadVersion, _programmeVersion);
        }
        else
        {
            ResetNow(channel.Title, "当前暂无节目");
            NowBadgeText.Text = BadgeText(channel);
            LoadHeroAsync(IsUsefulChannelLogo(channel.PosterPath) ? channel.PosterPath : null, _loadVersion, _programmeVersion);
        }

        _upcoming = _programmes.Where(p => p.StartMs > nowMs).ToList();
        RenderUpcoming();
        RenderCatchups(channel.Id, nowMs);
    }

    private void RenderCatchups(string channelId, long nowMs)
    {
        for (var i = _programmes.Count - 1; i >= 0; i--)
        {
            var programme = _programmes[i];
            if (programme.CatchupItemId(channelId, nowMs) is not { } itemId)
            {
                continue;
            }

            var start = DateTimeOffset.FromUnixTimeMilliseconds(programme.StartMs).ToLocalTime();
            var label = $"{start:MM-dd HH:mm}   {DisplayTitle(programme.Title)}";
            var row = new DockPanel { Margin = new Thickness(0, 5, 0, 5) };
            var button = new Button
            {
                Content = "回看",
                Style = (Style)FindResource("GhostButton"),
                Padding = new Thickness(12, 6, 12, 6),
            };
            System.Windows.Automation.AutomationProperties.SetName(button, "回看 " + label);
            button.Click += async (_, _) => await PlayItemAsync(itemId);
            DockPanel.SetDock(button, Dock.Right);
            row.Children.Add(button);
            row.Children.Add(new TextBlock
            {
                Text = label,
                ToolTip = label,
                TextTrimming = TextTrimming.CharacterEllipsis,
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(0, 0, 12, 0),
            });
            CatchupHost.Children.Add(row);
        }

        CatchupSection.Visibility = CatchupHost.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void RenderUpcoming()
    {
        ProgrammesHost.Children.Clear();
        if (_upcoming.Count == 0)
        {
            UpcomingSection.Visibility = Visibility.Collapsed;
            ShowAllButton.Visibility = Visibility.Collapsed;
            return;
        }

        UpcomingSection.Visibility = Visibility.Visible;
        var items = _showAllUpcoming ? _upcoming : _upcoming.Take(6).ToList();
        foreach (var programme in items)
        {
            var row = new Grid { Margin = new Thickness(0, 0, 0, 0) };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(66) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var time = new TextBlock
            {
                Text = StartTime(programme),
                VerticalAlignment = VerticalAlignment.Center,
                FontSize = (double)FindResource("TokenTypeCaption"),
            };
            time.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            row.Children.Add(time);

            var title = new TextBlock
            {
                Text = DisplayTitle(programme.Title),
                TextTrimming = TextTrimming.CharacterEllipsis,
                VerticalAlignment = VerticalAlignment.Center,
                FontSize = 14,
                Margin = new Thickness(0, 0, 12, 0),
            };
            title.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
            Grid.SetColumn(title, 1);
            row.Children.Add(title);

            var duration = new TextBlock
            {
                Text = DurationText(programme),
                VerticalAlignment = VerticalAlignment.Center,
                FontSize = (double)FindResource("TokenTypeCaption"),
            };
            duration.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            Grid.SetColumn(duration, 2);
            row.Children.Add(duration);

            var border = new Border
            {
                Child = row,
                Padding = new Thickness(0, 10, 0, 10),
                BorderThickness = new Thickness(0, 0, 0, 1),
            };
            border.SetResourceReference(Border.BorderBrushProperty, "HairlineBrush");
            ProgrammesHost.Children.Add(border);
        }

        if (_upcoming.Count > 6)
        {
            ShowAllButton.Content = _showAllUpcoming ? "收起节目单" : "完整节目单 >";
            ShowAllButton.Visibility = Visibility.Visible;
        }
        else
        {
            ShowAllButton.Visibility = Visibility.Collapsed;
        }
    }

    private async void LoadHeroAsync(string? path, long loadVersion, long programmeVersion)
    {
        if (string.IsNullOrWhiteSpace(path))
        {
            ClearHero();
            return;
        }

        var bitmap = await PosterLoader.LoadAsync(path, 1280);
        if (loadVersion != _loadVersion || programmeVersion != _programmeVersion)
        {
            return;
        }

        HeroImage.Source = bitmap;
        HeroImage.Visibility = bitmap is null ? Visibility.Collapsed : Visibility.Visible;
    }

    private void ClearHero()
    {
        HeroImage.Source = null;
        HeroImage.Visibility = Visibility.Collapsed;
    }

    private void ResetNow(string title, string subtitle)
    {
        NowTitle.Text = title;
        NowSubtitle.Text = subtitle;
        NowProgress.Value = 0;
        NowProgress.Visibility = Visibility.Collapsed;
        NowElapsed.Text = string.Empty;
        NowRemaining.Text = string.Empty;
        NowBadgeText.Text = "正在直播";
        StatusText.Text = string.Empty;
    }

    private static string? ReadableResolution(string? raw) => DisplayResolution.Readable(raw);

    private static string BadgeText(MediaItemDto channel)
    {
        var resolution = ReadableResolution(channel.Resolution);
        return string.IsNullOrEmpty(resolution) ? "正在直播" : "正在直播 · " + resolution;
    }

    private static string StartTime(LiveProgrammeDto programme) =>
        DateTimeOffset.FromUnixTimeMilliseconds(programme.StartMs).ToLocalTime().ToString("HH:mm", CultureInfo.CurrentCulture);

    private static string TimeRange(LiveProgrammeDto programme)
    {
        var start = StartTime(programme);
        if (programme.EndMs is not { } endMs)
        {
            return start;
        }
        return start + " – " + DateTimeOffset.FromUnixTimeMilliseconds(endMs).ToLocalTime().ToString("HH:mm", CultureInfo.CurrentCulture);
    }

    private static string DurationText(LiveProgrammeDto programme)
    {
        if (programme.EndMs is not { } endMs || endMs <= programme.StartMs)
        {
            return string.Empty;
        }
        return Math.Max(1, (int)Math.Round((endMs - programme.StartMs) / 60000.0)).ToString(CultureInfo.CurrentCulture) + " 分钟";
    }

    private void OnShowAllClick(object sender, RoutedEventArgs e)
    {
        _showAllUpcoming = !_showAllUpcoming;
        RenderUpcoming();
    }

    private async void OnWatchLiveClick(object sender, RoutedEventArgs e)
    {
        if (_channel is not null)
        {
            await PlayItemAsync(_channel.Id);
        }
    }

    private async void OnRefreshClick(object sender, RoutedEventArgs e)
    {
        if (_group is not null)
        {
            await LoadChannelsAsync();
        }
    }

    private async Task PlayItemAsync(string itemId)
    {
        var core = AppServices.Instance.Core;
        if (core is null || !core.IsValid)
        {
            StatusText.Text = "媒体源尚未连接。";
            return;
        }

        StatusText.Text = "正在解析播放地址…";
        var result = await Task.Run(() => core.PlaySource(itemId));
        if (!result.Ok)
        {
            StatusText.Text = "播放失败：" + result.Error;
            return;
        }

        StatusText.Text = string.Empty;
        PlayWindow.OpenLive(Window.GetWindow(this), result.Data!);
    }

    private sealed class ChannelRow : INotifyPropertyChanged
    {
        private BitmapSource? _logo;
        private string _currentProgram = string.Empty;
        private bool _isCurrent;

        public ChannelRow(MediaItemDto item, Brush badgeBrush)
        {
            Item = item;
            BadgeBrush = badgeBrush;
        }

        public MediaItemDto Item { get; }
        public Brush BadgeBrush { get; }
        public string Title => Item.Title;
        public string Initial => BadgeLabel(Item.Title);
        public BitmapSource? Logo
        {
            get => _logo;
            set
            {
                if (ReferenceEquals(_logo, value)) return;
                _logo = value;
                OnPropertyChanged();
                OnPropertyChanged(nameof(LogoVisibility));
                OnPropertyChanged(nameof(BadgeVisibility));
            }
        }
        public Visibility LogoVisibility => _logo is null ? Visibility.Collapsed : Visibility.Visible;
        public Visibility BadgeVisibility => _logo is null ? Visibility.Visible : Visibility.Collapsed;
        public string CurrentProgram
        {
            get => _currentProgram;
            set
            {
                var next = DisplayTitle(value);
                if (_currentProgram == next) return;
                _currentProgram = next;
                OnPropertyChanged();
                OnPropertyChanged(nameof(SubtitleVisibility));
            }
        }
        public Visibility SubtitleVisibility => string.IsNullOrEmpty(_currentProgram) ? Visibility.Collapsed : Visibility.Visible;
        public bool IsCurrent
        {
            get => _isCurrent;
            set
            {
                if (_isCurrent == value) return;
                _isCurrent = value;
                OnPropertyChanged();
                OnPropertyChanged(nameof(CurrentDotVisibility));
            }
        }
        public Visibility CurrentDotVisibility => _isCurrent ? Visibility.Visible : Visibility.Collapsed;

        public event PropertyChangedEventHandler? PropertyChanged;

        private void OnPropertyChanged([CallerMemberName] string? name = null) =>
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));
    }

    private sealed record SourceOption(string Id, string Name);
}
