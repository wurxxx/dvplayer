using System.ComponentModel;
using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media;
using System.Windows.Shapes;
using DvPlayer.Player;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 设置页。顶栏下面是分段（通用 / 列表 / 播放 / 关于），
/// 每一项是分组卡片里的一行「标题 + 说明 + 右侧控件」。
/// 媒体源不再混在这里，单独的「媒体源」页管。
/// </summary>
public partial class SettingsPage : Page
{
    private bool _ready;

    /// <summary>字幕样式滑杆正在按设置回填：别把回填当成用户改动。</summary>
    private bool _syncingSubtitleStyle;

    /// <summary>弹幕控件正在回填：别把回填当成用户改动。</summary>
    private bool _danmakuSyncing;
    /// <summary>自定义源检测结果（按地址）与进行中的地址。</summary>
    private readonly Dictionary<string, string> _danmakuChecks = new();
    private readonly HashSet<string> _danmakuChecking = new();
    private bool _updateAutoChecked;
    private bool _checkingUpdate;
    private bool _installingUpdate;
    /// <summary>这次更新下载拿得到总字节数吗？拿不到就别画死的 0% 进度条。</summary>
    private bool _updateTotalKnown;
    private UpdateCheckResult? _updateResult;
    private CancellationTokenSource? _traktLogin;

    /// <summary>自定义取色：滑块在程序里赋初值时别当成用户改动。</summary>
    private bool _accentReady;

    /// <summary>取色面板里正在预览的颜色。</summary>
    private Color _accentDraft;

    /// <summary>这次打开面板有没有拖过滑块：没拖过就关掉，不该悄悄改成自定义色。</summary>
    private bool _accentCustomTouched;

    /// <summary>取色面板的宽度，和 XAML 里 Border 的 Width 一致（右对齐时要用）。</summary>
    private const double AccentPopupWidth = 238;

    /// <summary>
    /// 打开设置页时显卡下拉里那一项的值。保存时只有和它不同才写回，
    /// 否则枚举失败（session 0 / 远程会话）时会把已选显卡悄悄清掉。
    /// </summary>
    private string _loadedVideoAdapter = "";

    private readonly System.Windows.Threading.DispatcherTimer _saveTimer = new()
    {
        Interval = TimeSpan.FromMilliseconds(500),
    };

    public SettingsPage()
    {
        InitializeComponent();
        _saveTimer.Tick += (_, _) =>
        {
            _saveTimer.Stop();
            SaveExtras();
        };
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.ConnectionChanged += OnConnectionChanged;

        // 播放窗是独立窗口：用户可能先在这页停着，再去播放窗改字幕样式。
        // 回到主窗口时重读一次，避免设置页还显示旧值。
        if (Window.GetWindow(this) is { } window)
        {
            window.Activated -= OnWindowActivated;
            window.Activated += OnWindowActivated;
        }

        LoadValues();
        RefreshSourceSummary();
        RefreshTraktState();

        AppVersionText.Text = AppServices.AppVersion;
        CoreVersionText.Text = AppServices.Instance.CoreVersion ?? "未加载";
    }

    private void OnSettingsScrollSizeChanged(object sender, SizeChangedEventArgs e)
    {
        // 内容列最多 880：宽屏居中、窄屏占满。列上的 MaxWidth 只限制上限，
        // 不会把整列居中，所以宽度按视口算，外层 Grid 用 Center 对齐。
        SettingsContent.Width = Math.Min(880, Math.Max(0, e.NewSize.Width));
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;

        if (Window.GetWindow(this) is { } window)
        {
            window.Activated -= OnWindowActivated;
        }

        // 还有没来得及写盘的输入：离开页面前补一次。
        if (_saveTimer.IsEnabled)
        {
            _saveTimer.Stop();
            SaveExtras();
        }
    }

    private void OnConnectionChanged(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(RefreshSourceSummary);

    private void OnWindowActivated(object? sender, EventArgs e)
    {
        RefreshSubtitleStyleFromSettings();
        RefreshDanmakuSettings();
    }

    private void LoadValues()
    {
        var settings = AppServices.Instance.Settings;

        _ready = false;

        AutoConnectSwitch.IsChecked = settings.AutoConnect;
        TraySwitch.IsChecked = settings.CloseToTray;
        ResolutionSwitch.IsChecked = settings.ShowResolution;
        ResumeSwitch.IsChecked = settings.ResumePlayback;
        PrefetchSwitch.IsChecked = settings.PrefetchNextEpisode;
        ShuffleSwitch.IsChecked = settings.LibraryShuffle;

        switch ((settings.Appearance ?? "system").ToLowerInvariant())
        {
            case "light":
                AppearanceLight.IsChecked = true;
                break;
            case "dark":
                AppearanceDark.IsChecked = true;
                break;
            default:
                AppearanceSystem.IsChecked = true;
                break;
        }

        SelectTag(StartPageBox, settings.StartPage);
        SelectContent(PageSizeBox, settings.PageSize.ToString());
        SelectTag(BufferSizeBox, settings.BufferSizeMb.ToString());
        SelectTag(HdrPeakBox, settings.HdrPeakNits.ToString());
        PlaybackVolumeSlider.Value = Math.Clamp(settings.PlaybackVolume, 0, 100);
        PlaybackVolumeText.Text = $"{(int)Math.Round(PlaybackVolumeSlider.Value)}%";
        RefreshSubtitleStyleFromSettings();
        LoadVideoAdapters();

        RefreshDanmakuSettings();
        TraktEnabledSwitch.IsChecked = settings.TraktEnabled ?? true;
        TraktIdBox.Text = settings.TraktClientId ?? "";
        TraktSecretBox.Value = settings.TraktClientSecret ?? "";
        SubtitleKeyBox.Value = settings.OpenSubtitlesApiKey ?? "";
        SubtitleUserBox.Text = settings.OpenSubtitlesUsername ?? "";
        SubtitlePassBox.Value = settings.OpenSubtitlesPassword ?? "";
        SubtitleLangBox.Text = settings.SubtitleLanguages ?? "";
        TmdbKeyBox.Value = settings.TmdbApiKey ?? "";
        TmdbProxyBox.Text = settings.TmdbProxy ?? "";
        GithubProxyBox.Text = settings.GithubProxy ?? "";
        MoviePilotUrlBox.Text = settings.MoviePilotUrl ?? "";
        MoviePilotTokenBox.Value = settings.MoviePilotToken ?? "";
        SubtitleLangBox.ToolTip = "默认 zh-cn,zh-tw,en";

        BuildAccentRow();

        _ready = true;
        RefreshExtrasHints();
    }

    private static void SelectTag(ComboBox box, string tag)
    {
        foreach (var item in box.Items.OfType<ComboBoxItem>())
        {
            if ((item.Tag as string) == tag)
            {
                box.SelectedItem = item;
                return;
            }
        }

        box.SelectedIndex = 0;
    }

    /// <summary>回填弹幕设置：加减行、字体 / 类型 / 简繁、开关、搜索记录、源、关键词。</summary>
    private void RefreshDanmakuSettings()
    {
        if (DanmakuSwitch is null || DanmakuSteppersPanel is null)
        {
            return;
        }

        var settings = AppServices.Instance.Settings.EffectiveDanmaku;
        _danmakuSyncing = true;
        try
        {
            DanmakuSwitch.IsChecked = settings.Enabled;
            DanmakuFontBox.SelectedIndex = settings.Font == DanmakuFont.Serif ? 1 : 0;
            DanmakuShowFloatingSwitch.IsChecked = settings.ShowFloating;
            DanmakuShowTopSwitch.IsChecked = settings.ShowTop;
            DanmakuShowBottomSwitch.IsChecked = settings.ShowBottom;
            SelectTag(DanmakuConvertBox, settings.Convert switch
            {
                DanmakuConvert.None => "none",
                DanmakuConvert.Traditional => "traditional",
                _ => "simplified",
            });
            DanmakuMatchYearSwitch.IsChecked = settings.MatchYear;
            DanmakuSkipShortSwitch.IsChecked = settings.SkipShortVideos;
            DanmakuFixedScrollSwitch.IsChecked = settings.FixedToScroll;
            DanmakuMergeSwitch.IsChecked = settings.MergeDuplicates;
            DanmakuSaveHistorySwitch.IsChecked = settings.SaveHistory;
            BuildDanmakuSteppers(settings);
            BuildDanmakuHistory(settings);
            BuildDanmakuSources(settings);
            BuildDanmakuKeywords(settings);
        }
        finally
        {
            _danmakuSyncing = false;
        }
    }

    private void BuildDanmakuSteppers(DanmakuSettings settings)
    {
        DanmakuSteppersPanel.Children.Clear();
        AddDanmakuStepper("延迟", value => value.DelaySeconds,
            (value, next) => value.DelaySeconds = next, DanmakuSettings.MinDelay,
            DanmakuSettings.MaxDelay, DanmakuSettings.StepDelay, 0,
            $"{settings.DelaySeconds} 秒");
        AddDanmakuStepper("字号", value => value.FontPercent,
            (value, next) => value.FontPercent = next, DanmakuSettings.MinFont,
            DanmakuSettings.MaxFont, DanmakuSettings.StepFont, 100,
            $"{settings.FontPercent}%");
        AddDanmakuStepper("描边", value => value.StrokeWidth,
            (value, next) => value.StrokeWidth = next, DanmakuSettings.MinStroke,
            DanmakuSettings.MaxStroke, DanmakuSettings.StepStroke, 2,
            settings.StrokeWidth == 0 ? "无" : settings.StrokeWidth.ToString());
        AddDanmakuStepper("行距", value => value.LineSpacingPercent,
            (value, next) => value.LineSpacingPercent = next, DanmakuSettings.MinLineSpacing,
            DanmakuSettings.MaxLineSpacing, DanmakuSettings.StepLineSpacing, 100,
            $"{settings.LineSpacingPercent}%");
        AddDanmakuStepper("速度", value => value.SpeedPercent,
            (value, next) => value.SpeedPercent = next, DanmakuSettings.MinSpeed,
            DanmakuSettings.MaxSpeed, DanmakuSettings.StepSpeed, 100,
            $"{settings.SpeedPercent}%");
        AddDanmakuStepper("不透明度", value => value.OpacityPercent,
            (value, next) => value.OpacityPercent = next, DanmakuSettings.MinOpacity,
            DanmakuSettings.MaxOpacity, DanmakuSettings.StepOpacity, 100,
            $"{settings.OpacityPercent}%");
        AddDanmakuStepper("显示区域", value => value.AreaPercent,
            (value, next) => value.AreaPercent = next, DanmakuSettings.MinArea,
            DanmakuSettings.MaxArea, DanmakuSettings.StepArea, 50,
            settings.AreaPercent == 100 ? "全屏" : $"{settings.AreaPercent}%");
        AddDanmakuStepper("行数", value => value.Lanes,
            (value, next) => value.Lanes = next, 0, DanmakuSettings.MaxLanes,
            DanmakuSettings.StepLanes, 0,
            settings.Lanes == 0 ? "自动" : $"{settings.Lanes} 行");
    }

    private void AddDanmakuStepper(string title, Func<DanmakuSettings, int> get,
        Action<DanmakuSettings, int> set, int min, int max, int step, int defaultValue,
        string text)
    {
        var row = new Grid { Margin = new Thickness(0, 3, 0, 3) };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        for (var i = 0; i < 4; i++)
        {
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        }

        row.Children.Add(new TextBlock
        {
            Text = title,
            FontSize = 14,
            Foreground = (Brush)FindResource("TextBrush"),
            VerticalAlignment = VerticalAlignment.Center,
        });

        var current = get(AppServices.Instance.Settings.EffectiveDanmaku);
        var minus = new Button
        {
            Content = "−",
            Style = (Style)FindResource("GhostButton"),
            Padding = new Thickness(7, 2, 7, 2),
            FontSize = (double)FindResource("TokenTypeCaption"),
            MinWidth = 28,
            VerticalAlignment = VerticalAlignment.Center,
            IsEnabled = current > min,
        };
        Grid.SetColumn(minus, 1);
        row.Children.Add(minus);

        var valueText = new TextBlock
        {
            Text = text,
            FontSize = 12.5,
            Foreground = (Brush)FindResource("FaintBrush"),
            Width = 68,
            TextAlignment = TextAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        Grid.SetColumn(valueText, 2);
        row.Children.Add(valueText);

        var plus = new Button
        {
            Content = "+",
            Style = (Style)FindResource("GhostButton"),
            Padding = new Thickness(7, 2, 7, 2),
            FontSize = (double)FindResource("TokenTypeCaption"),
            MinWidth = 28,
            VerticalAlignment = VerticalAlignment.Center,
            IsEnabled = current < max,
        };
        Grid.SetColumn(plus, 3);
        row.Children.Add(plus);

        var reset = new Button
        {
            Content = "↺",
            Style = (Style)FindResource("GhostButton"),
            Padding = new Thickness(5, 2, 5, 2),
            FontSize = 11,
            Margin = new Thickness(4, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
            ToolTip = "恢复默认",
            Visibility = current == defaultValue ? Visibility.Collapsed : Visibility.Visible,
        };
        Grid.SetColumn(reset, 4);
        row.Children.Add(reset);

        DanmakuSteppersPanel.Children.Add(row);

        void Change(int delta)
        {
            var settings = AppServices.Instance.Settings.EffectiveDanmaku;
            var target = Math.Clamp(get(settings) + delta, min, max);
            UpdateDanmakuSettings(settings.Clone(value => set(value, target)));
        }

        minus.Click += (_, _) => Change(-step);
        plus.Click += (_, _) => Change(step);
        reset.Click += (_, _) => UpdateDanmakuSettings(
            AppServices.Instance.Settings.EffectiveDanmaku
                .Clone(value => set(value, defaultValue)));
    }

    private void BuildDanmakuHistory(DanmakuSettings settings)
    {
        DanmakuHistoryPanel.Children.Clear();
        DanmakuHistoryClearButton.Visibility = settings.SearchHistory.Count == 0
            ? Visibility.Collapsed
            : Visibility.Visible;
        if (settings.SearchHistory.Count == 0)
        {
            DanmakuHistoryPanel.Children.Add(new TextBlock
            {
                Text = "还没有搜索记录；播放页「弹幕 → 搜索」里搜过的片会记在这里。",
                FontSize = 12.5,
                Foreground = (Brush)FindResource("FaintBrush"),
                TextWrapping = TextWrapping.Wrap,
            });
            return;
        }

        foreach (var entry in settings.SearchHistory)
        {
            var row = new Grid { Margin = new Thickness(0, 2, 0, 2) };
            row.ColumnDefinitions.Add(new ColumnDefinition());
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var label = entry.Title
                        + (entry.Year is { } year ? $" · {year}" : "")
                        + (entry.Episode is { } episode ? $" 第 {episode} 集" : "");
            row.Children.Add(new TextBlock
            {
                Text = label,
                FontSize = 12.5,
                Foreground = (Brush)FindResource("TextBrush"),
                TextTrimming = TextTrimming.CharacterEllipsis,
                VerticalAlignment = VerticalAlignment.Center,
            });
            var remove = new Button
            {
                Content = "×",
                Tag = entry,
                Style = (Style)FindResource("GhostButton"),
                Padding = new Thickness(6, 1, 6, 1),
                FontSize = 12.5,
            };
            remove.Click += (_, _) =>
            {
                var current = AppServices.Instance.Settings.EffectiveDanmaku;
                UpdateDanmakuSettings(current.Clone(value => value.SearchHistory.Remove(entry)));
            };
            Grid.SetColumn(remove, 1);
            row.Children.Add(remove);
            DanmakuHistoryPanel.Children.Add(row);
        }
    }

    private void BuildDanmakuSources(DanmakuSettings settings)
    {
        DanmakuSourcesPanel.Children.Clear();
        foreach (var source in settings.CustomSources)
        {
            var row = new Grid { Margin = new Thickness(0, 4, 0, 4) };
            row.ColumnDefinitions.Add(new ColumnDefinition());
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var info = new StackPanel();
            info.Children.Add(new TextBlock
            {
                Text = source.Name,
                FontSize = 12.5,
                Foreground = (Brush)FindResource(source.Enabled ? "TextBrush" : "FaintBrush"),
            });
            info.Children.Add(new TextBlock
            {
                Text = source.Url,
                FontSize = 11.5,
                Foreground = (Brush)FindResource("FaintBrush"),
                TextTrimming = TextTrimming.CharacterEllipsis,
            });
            if (_danmakuChecks.TryGetValue(source.Url, out var status))
            {
                info.Children.Add(new TextBlock
                {
                    Text = status,
                    FontSize = 11.5,
                    Foreground = (Brush)FindResource("FaintBrush"),
                });
            }
            else if (_danmakuChecking.Contains(source.Url))
            {
                info.Children.Add(new TextBlock
                {
                    Text = "检测中…",
                    FontSize = 11.5,
                    Foreground = (Brush)FindResource("FaintBrush"),
                });
            }

            row.Children.Add(info);
            var check = new Button
            {
                Content = "检测",
                Tag = source.Url,
                Style = (Style)FindResource("GhostButton"),
                Padding = new Thickness(8, 3, 8, 3),
                FontSize = 12.5,
                Margin = new Thickness(8, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
            };
            check.Click += OnDanmakuSourceCheckClick;
            Grid.SetColumn(check, 1);
            row.Children.Add(check);

            var toggle = new ToggleButton
            {
                Tag = source.Url,
                Style = (Style)FindResource("Switch"),
                IsChecked = source.Enabled,
                VerticalAlignment = VerticalAlignment.Center,
                Margin = new Thickness(8, 0, 0, 0),
            };
            toggle.Click += OnDanmakuSourceToggleClick;
            Grid.SetColumn(toggle, 2);
            row.Children.Add(toggle);

            var remove = new Button
            {
                Content = "×",
                Tag = source.Url,
                Style = (Style)FindResource("GhostButton"),
                Padding = new Thickness(6, 1, 6, 1),
                FontSize = 12.5,
                Margin = new Thickness(6, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center,
            };
            remove.Click += OnDanmakuSourceDeleteClick;
            Grid.SetColumn(remove, 3);
            row.Children.Add(remove);
            DanmakuSourcesPanel.Children.Add(row);
        }
    }

    private void BuildDanmakuKeywords(DanmakuSettings settings)
    {
        DanmakuKeywordPanel.Children.Clear();
        foreach (var word in settings.BlockKeywords)
        {
            var chip = new Button
            {
                Content = $"{word}  ×",
                Tag = word,
                Style = (Style)FindResource("GhostButton"),
                Padding = new Thickness(8, 3, 8, 3),
                FontSize = 11.5,
                Margin = new Thickness(0, 0, 6, 6),
            };
            chip.Click += (_, _) =>
            {
                var current = AppServices.Instance.Settings.EffectiveDanmaku;
                UpdateDanmakuSettings(current.Clone(value =>
                    value.BlockKeywords = value.BlockKeywords
                        .Where(item => item != word).ToList()));
            };
            DanmakuKeywordPanel.Children.Add(chip);
        }
    }

    private void UpdateDanmakuSettings(DanmakuSettings next)
    {
        var normalized = next.Normalized();
        var settings = AppServices.Instance.Settings;
        settings.Danmaku = normalized;
        settings.Save();
        StatusText.Text = "已保存";
        RefreshDanmakuSettings();
        NotifyDanmakuChanged();
    }

    private void OnDanmakuFontChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_danmakuSyncing || DanmakuFontBox.SelectedItem is not ComboBoxItem item)
        {
            return;
        }

        var font = (item.Tag as string) == "serif" ? DanmakuFont.Serif : DanmakuFont.System;
        UpdateDanmakuSettings(AppServices.Instance.Settings.EffectiveDanmaku
            .Clone(value => value.Font = font));
    }

    private void OnDanmakuTypeChanged(object sender, RoutedEventArgs e)
    {
        if (_danmakuSyncing || DanmakuShowFloatingSwitch is null)
        {
            return;
        }

        UpdateDanmakuSettings(AppServices.Instance.Settings.EffectiveDanmaku.Clone(value =>
        {
            value.ShowFloating = DanmakuShowFloatingSwitch.IsChecked == true;
            value.ShowTop = DanmakuShowTopSwitch.IsChecked == true;
            value.ShowBottom = DanmakuShowBottomSwitch.IsChecked == true;
        }));
    }

    private void OnDanmakuConvertChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_danmakuSyncing || DanmakuConvertBox.SelectedItem is not ComboBoxItem item)
        {
            return;
        }

        var convert = (item.Tag as string) switch
        {
            "none" => DanmakuConvert.None,
            "traditional" => DanmakuConvert.Traditional,
            _ => DanmakuConvert.Simplified,
        };
        UpdateDanmakuSettings(AppServices.Instance.Settings.EffectiveDanmaku
            .Clone(value => value.Convert = convert));
    }

    private void OnDanmakuSwitchChanged(object sender, RoutedEventArgs e)
    {
        if (_danmakuSyncing || DanmakuMatchYearSwitch is null)
        {
            return;
        }

        UpdateDanmakuSettings(AppServices.Instance.Settings.EffectiveDanmaku.Clone(value =>
        {
            value.MatchYear = DanmakuMatchYearSwitch.IsChecked == true;
            value.SkipShortVideos = DanmakuSkipShortSwitch.IsChecked == true;
            value.FixedToScroll = DanmakuFixedScrollSwitch.IsChecked == true;
            value.MergeDuplicates = DanmakuMergeSwitch.IsChecked == true;
            value.SaveHistory = DanmakuSaveHistorySwitch.IsChecked == true;
        }));
    }

    private void OnDanmakuHistoryClearClick(object sender, RoutedEventArgs e)
    {
        UpdateDanmakuSettings(AppServices.Instance.Settings.EffectiveDanmaku
            .Clone(value => value.SearchHistory.Clear()));
    }

    private void OnDanmakuSourceAddClick(object sender, RoutedEventArgs e)
    {
        var source = new DanmakuSource(DanmakuSourceNameBox.Text, DanmakuSourceUrlBox.Text)
            .Normalized();
        var settings = AppServices.Instance.Settings.EffectiveDanmaku;
        if (source is null)
        {
            DanmakuSourceError.Text = "名称不能为空，地址要以 http(s):// 开头";
            return;
        }

        if (settings.CustomSources.Count >= DanmakuSettings.MaxSources)
        {
            DanmakuSourceError.Text = $"最多添加 {DanmakuSettings.MaxSources} 个自定义源";
            return;
        }

        if (settings.CustomSources.Any(item => item.Url == source.Url))
        {
            DanmakuSourceError.Text = "这个地址已经加过了";
            return;
        }

        DanmakuSourceError.Text = "";
        DanmakuSourceNameBox.Text = "";
        DanmakuSourceUrlBox.Text = "";
        UpdateDanmakuSettings(settings.Clone(value => value.CustomSources.Add(source)));
    }

    private void OnDanmakuSourceToggleClick(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton { Tag: string url } toggle)
        {
            return;
        }

        var settings = AppServices.Instance.Settings.EffectiveDanmaku;
        UpdateDanmakuSettings(settings.Clone(value =>
        {
            var index = value.CustomSources.FindIndex(item => item.Url == url);
            if (index >= 0)
            {
                value.CustomSources[index] =
                    value.CustomSources[index] with { Enabled = toggle.IsChecked == true };
            }
        }));
    }

    private void OnDanmakuSourceDeleteClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string url })
        {
            return;
        }

        var settings = AppServices.Instance.Settings.EffectiveDanmaku;
        UpdateDanmakuSettings(settings.Clone(value =>
        {
            value.CustomSources.RemoveAll(item => item.Url == url);
            if (value.SourceUrl == url) value.SourceUrl = DanmakuSource.BuiltInUrl;
        }));
    }

    /// <summary>检测连通：后台跑，结果只留在界面状态里，不落盘、不写日志。</summary>
    private async void OnDanmakuSourceCheckClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string url } || !_danmakuChecking.Add(url))
        {
            return;
        }

        RefreshDanmakuSourcesOnly();
        var result = await DanmakuService.Shared.PingAsync(url);
        _danmakuChecking.Remove(url);
        _danmakuChecks[url] = result;
        RefreshDanmakuSourcesOnly();
    }

    private void RefreshDanmakuSourcesOnly()
        => BuildDanmakuSources(AppServices.Instance.Settings.EffectiveDanmaku);

    private void OnDanmakuKeywordAddClick(object sender, RoutedEventArgs e)
    {
        var settings = AppServices.Instance.Settings.EffectiveDanmaku;
        var next = settings.AddingKeyword(DanmakuKeywordBox.Text);
        DanmakuKeywordBox.Text = "";
        if (next != settings)
        {
            UpdateDanmakuSettings(next);
        }
    }

    private void OnDanmakuResetClick(object sender, RoutedEventArgs e)
        => UpdateDanmakuSettings(new DanmakuSettings());

    /// <summary>设置页改了任一项弹幕外观：复用音量 / 字幕那套同步，让开着的播放窗立刻重载。</summary>
    private static void NotifyDanmakuChanged()
    {
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplyDanmakuSettings();
        }
    }

    private static void SelectContent(ComboBox box, string content)
    {
        foreach (var item in box.Items.OfType<ComboBoxItem>())
        {
            if ((item.Content as string) == content)
            {
                box.SelectedItem = item;
                return;
            }
        }

        box.SelectedIndex = 1;
    }

    /// <summary>
    /// 显卡下拉：第一项永远是「自动」，后面接 DXGI 枚举到的真实显卡。
    /// 枚举失败（没有 DXGI / 远程会话）时就只剩「自动」。
    /// </summary>
    private void LoadVideoAdapters()
    {
        VideoAdapterBox.Items.Clear();

        // 显卡描述可能很长（NVIDIA GeForce RTX … Laptop GPU），用带省略号的
        // TextBlock 撑住，悬停显示完整名字，避免在 240 宽的下拉里被硬切。
        static ComboBoxItem Option(string text, string tag) => new()
        {
            Content = new TextBlock
            {
                Text = text,
                TextTrimming = TextTrimming.CharacterEllipsis,
                MaxWidth = 196,
                ToolTip = text,
            },
            Tag = tag,
        };

        VideoAdapterBox.Items.Add(Option("自动（系统默认）", ""));

        var all = VideoAdapters.All();
        foreach (var name in all)
        {
            VideoAdapterBox.Items.Add(Option(name, name));
        }

        // 和播放侧用同一套规则回显（完全相等 → 单向前缀）；解析不到就停在
        // 「自动」，但保存时不会覆盖原值（见 _loadedVideoAdapter）。
        var stored = AppServices.Instance.Settings.VideoAdapter ?? "";
        var target = VideoAdapters.Match(stored, all);
        VideoAdapterBox.SelectedIndex = 0;
        if (target is not null)
        {
            foreach (var item in VideoAdapterBox.Items.OfType<ComboBoxItem>())
            {
                if (string.Equals(item.Tag as string, target, StringComparison.OrdinalIgnoreCase))
                {
                    VideoAdapterBox.SelectedItem = item;
                    break;
                }
            }
        }

        _loadedVideoAdapter = (VideoAdapterBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "";
    }

    private void RefreshSourceSummary()
    {
        var services = AppServices.Instance;
        var total = services.Settings.Sources.Count;
        var ok = services.Connections.Count(c => c.Ok);

        SourceSummaryText.Text = total == 0
            ? "还没有配置媒体源"
            : ok == total
                ? $"{total} 个源，全部已连接"
                : $"{total} 个源，{ok} 个已连接";
    }

    /// <summary>自检用：不用点分段按钮，直接切到某个设置分组。</summary>
    public void ShowTabForShot(string key)
    {
        switch (key)
        {
            case "list":
                ListSegment.IsChecked = true;
                break;
            case "play":
                PlaySegment.IsChecked = true;
                break;
            case "extras":
                ExtrasSegment.IsChecked = true;
                break;
            case "trakt":
                TraktSegment.IsChecked = true;
                break;
            case "about":
                AboutSegment.IsChecked = true;
                break;
            default:
                GeneralSegment.IsChecked = true;
                break;
        }
    }

    /// <summary>自检用：设置页滚动一段，让首屏以下的项（弹幕「类型」这类）进画面。</summary>
    public void ScrollForShot(double offset) => SettingsScroll.ScrollToVerticalOffset(offset);

    private void OnTabChanged(object sender, RoutedEventArgs e)
    {
        if (GeneralPanel is null)
        {
            return;
        }

        GeneralPanel.Visibility = Visible(GeneralSegment);
        ListPanel.Visibility = Visible(ListSegment);
        PlayPanel.Visibility = Visible(PlaySegment);
        ExtrasPanel.Visibility = Visible(ExtrasSegment);
        TraktPanel.Visibility = Visible(TraktSegment);
        AboutPanel.Visibility = Visible(AboutSegment);

        // 第一次打开「关于」自动查一次；服务层有 10 分钟缓存，切分段不会反复打接口。
        if (AboutSegment.IsChecked == true && !_updateAutoChecked)
        {
            _updateAutoChecked = true;
            _ = CheckUpdatesAsync(force: false);
        }

        static Visibility Visible(RadioButton button) =>
            button.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
    }

    // —— 关于：项目地址 / 更新检查 ——

    private void OnProjectLinkClick(object sender, System.Windows.Input.MouseButtonEventArgs e) =>
        OpenUrl(UpdateService.RepoUrl);

    private async void OnCheckUpdateClick(object sender, RoutedEventArgs e)
    {
        // 已经发现新版本：有安装包就在应用内更新，没有就开浏览器的发布页。
        if (_updateResult is
            {
                Status: UpdateCheckStatus.Available,
                AssetUrl: { Length: > 0 } asset,
                Version: { Length: > 0 } version,
            })
        {
            await InstallUpdateAsync(asset, version,
                _updateResult.AssetSha256, _updateResult.AssetSize);
            return;
        }

        if (_updateResult is { Status: UpdateCheckStatus.Available, Url: { Length: > 0 } url })
        {
            OpenUrl(url);
            return;
        }

        await CheckUpdatesAsync(force: true);
    }

    /// <summary>设置页里直接更新：下载安装包 → 静默安装并退出（安装器会重开）。</summary>
    private async Task InstallUpdateAsync(string assetUrl, string version,
                                         string? sha256, long? size)
    {
        if (_installingUpdate)
        {
            return;
        }

        _installingUpdate = true;
        _updateTotalKnown = false;
        RenderUpdateState();
        UpdateStatusText.Text = $"正在下载 v{version}…";

        // UI 线程创建 Progress<T>，回调也在 UI 线程，直接更新关于区。
        var progress = new Progress<UpdateDownloadProgress>(p =>
        {
            UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            if (p.Verifying)
            {
                UpdateStatusText.Text = "正在校验安装包…";
                return;
            }
            UpdateStatusText.Text = UpdateInstaller.FormatProgressText(version, p);
            if (p.TotalBytes <= 0)
            {
                // 没有总量：只保留文字（已下载 + 速度），不显示卡在 0% 的进度条。
                _updateTotalKnown = false;
                UpdateProgress.Value = 0;
                UpdateProgress.Visibility = Visibility.Collapsed;
                return;
            }

            _updateTotalKnown = true;
            UpdateProgress.Value = UpdateInstaller.ProgressPercent(p);
            UpdateProgress.Visibility = Visibility.Visible;
        });

        string setup;
        try
        {
            var proxy = AppServices.Instance.Settings.GithubProxy;
            setup = await UpdateInstaller.DownloadAsync(
                assetUrl, proxy, version, sha256, size, CancellationToken.None, progress);
        }
        catch (Exception ex)
        {
            FinishUpdateWithError("下载失败：" + ex.Message);
            return;
        }

        UpdateStatusText.Text = "正在启动安装程序，完成后会自动重新打开…";
        try
        {
            UpdateInstaller.RunAndExit(setup);
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            FinishUpdateWithError("已取消安装（需要管理员权限）。");
        }
        catch (Exception ex)
        {
            FinishUpdateWithError("无法启动安装程序：" + ex.Message);
        }
    }

    private void FinishUpdateWithError(string message)
    {
        _installingUpdate = false;
        RenderUpdateState();
        UpdateStatusText.Text = message;
        UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty,
            "DangerBrush");
    }

    private async Task CheckUpdatesAsync(bool force)
    {
        if (_checkingUpdate)
        {
            return;
        }

        _checkingUpdate = true;
        RenderUpdateState();

        try
        {
            _updateResult = await UpdateService.CheckAsync(
                    AppServices.AppVersion,
                    AppServices.Instance.Settings.GithubProxy,
                    force)
                .ConfigureAwait(true);
        }
        finally
        {
            _checkingUpdate = false;
            RenderUpdateState();
        }
    }

    private void RenderUpdateState()
    {
        UpdateButton.IsEnabled = !_checkingUpdate && !_installingUpdate;

        // 只有真正下载且拿得到总字节数时才显示确定进度条；否则归零隐藏（转圈由文字区域承担）。
        UpdateProgress.Visibility = (_installingUpdate && _updateTotalKnown)
            ? Visibility.Visible
            : Visibility.Collapsed;
        if (!_installingUpdate)
        {
            UpdateProgress.Value = 0;
        }

        if (_installingUpdate)
        {
            UpdateButton.Content = "更新中…";
            UpdateStatusText.Text = "正在下载安装包…";
            UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            return;
        }

        if (_checkingUpdate)
        {
            UpdateButton.Content = "检查中…";
            UpdateStatusText.Text = "正在检查…";
            UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            return;
        }

        switch (_updateResult?.Status)
        {
            case UpdateCheckStatus.Available:
                UpdateButton.Content = string.IsNullOrEmpty(_updateResult.AssetUrl)
                    ? "自己下载"
                    : "立即更新";
                UpdateStatusText.Text = _updateResult.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "AccentInkBrush");
                break;
            case UpdateCheckStatus.UpToDate:
                UpdateButton.Content = "重新检查";
                UpdateStatusText.Text = _updateResult.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "SuccessBrush");
                break;
            case UpdateCheckStatus.NoRelease:
                UpdateButton.Content = "重新检查";
                UpdateStatusText.Text = _updateResult.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
                break;
            case UpdateCheckStatus.Failed:
                UpdateButton.Content = "重新检查";
                UpdateStatusText.Text = _updateResult!.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
                break;
            default:
                UpdateButton.Content = "检查更新";
                UpdateStatusText.Text = "还没有检查过";
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
                break;
        }
    }

    /// <summary>外观分段：跟随系统 / 深色 / 浅色，当场生效并写回设置。</summary>
    private void OnAppearanceChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready)
        {
            return;
        }

        var mode = AppearanceLight.IsChecked == true
            ? "light"
            : AppearanceDark.IsChecked == true
                ? "dark"
                : "system";

        var settings = AppServices.Instance.Settings;
        settings.Appearance = mode;
        settings.Save();
        ThemeService.Apply(mode);
        StatusText.Text = "已保存";
    }

    // —— 主题色 ——

    /// <summary>
    /// 预设色块：一行圆点，当前色打勾 + 外圈。写在代码里而不是 XAML，
    /// 是因为选中态要跟着 <see cref="ThemeService.Accent"/>（含 --accent 自检）走。
    /// </summary>
    private void BuildAccentRow()
    {
        AccentRow.Children.Clear();

        var stored = ThemeService.Accent;
        var selectedId = AccentTheme.Preset(stored)?.Id;
        var customColor = AccentTheme.Custom(stored);

        foreach (var preset in AccentTheme.Presets)
        {
            var selected = preset.Id == selectedId;
            var cell = new Grid { Width = 28, Height = 28 };

            cell.Children.Add(new Ellipse
            {
                Width = 20,
                Height = 20,
                Fill = new SolidColorBrush(preset.Fill),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            });

            if (selected)
            {
                cell.Children.Add(new Ellipse
                {
                    Width = 24,
                    Height = 24,
                    Stroke = (Brush)FindResource("TextBrush"),
                    StrokeThickness = 1,
                    Opacity = 0.45,
                });
                cell.Children.Add(new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 9.5,
                    Foreground = new SolidColorBrush(AccentTheme.OnFill(preset.Fill)),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                });
            }

            var button = new Button
            {
                Content = cell,
                Style = (Style)FindResource("SwatchButton"),
                Tag = preset.Id,
                ToolTip = preset.Title,
            };
            button.Click += OnAccentPresetClick;
            AccentRow.Children.Add(button);
        }

        // 自定义：当前就是自定义色时，按钮前面带一个小圆点显示它。
        if (customColor is { } custom)
        {
            var panel = new StackPanel { Orientation = Orientation.Horizontal };
            panel.Children.Add(new Ellipse
            {
                Width = 11,
                Height = 11,
                Fill = new SolidColorBrush(custom),
                Margin = new Thickness(0, 0, 5, 0),
                VerticalAlignment = VerticalAlignment.Center,
            });
            panel.Children.Add(new TextBlock
            {
                Text = "自定义",
                VerticalAlignment = VerticalAlignment.Center,
            });
            AccentCustomButton.Content = panel;
            AccentCustomButton.FontWeight = FontWeights.SemiBold;
            AccentCustomButton.SetResourceReference(Control.ForegroundProperty, "AccentInkBrush");
        }
        else
        {
            AccentCustomButton.Content = "自定义";
            AccentCustomButton.FontWeight = FontWeights.Normal;
            AccentCustomButton.SetResourceReference(Control.ForegroundProperty, "TextBrush");
        }
    }

    private void OnAccentPresetClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string id })
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        settings.AccentColor = id;
        settings.Save();
        ThemeService.ApplyAccent(id);
        BuildAccentRow();
        StatusText.Text = "已保存";
    }

    /// <summary>自定义取色：从当前主色起步，拖动滑块即时生效。</summary>
    private void OnAccentCustomClick(object sender, RoutedEventArgs e)
    {
        var fill = AccentTheme.Custom(AppServices.Instance.Settings.AccentColor)
                   ?? ThemeService.AccentFill;

        _accentCustomTouched = false;
        _accentReady = false;
        AccentRed.Value = fill.R;
        AccentGreen.Value = fill.G;
        AccentBlue.Value = fill.B;
        _accentReady = true;

        UpdateAccentDraft(apply: false);

        // 右对齐到按钮：默认 Placement=Bottom 是左对齐，按钮本来就靠卡片右边，
        // 弹层再往右就出窗口了（窄屏 / 窗口贴边时右边一整列点不到）。
        AccentPopup.HorizontalOffset = AccentCustomButton.ActualWidth - AccentPopupWidth;
        AccentPopup.IsOpen = true;
    }

    private void OnAccentSliderChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (!_accentReady)
        {
            return;
        }

        _accentCustomTouched = true;
        UpdateAccentDraft(apply: true);
    }

    private void UpdateAccentDraft(bool apply)
    {
        _accentDraft = Color.FromRgb(
            (byte)Math.Round(AccentRed.Value),
            (byte)Math.Round(AccentGreen.Value),
            (byte)Math.Round(AccentBlue.Value));

        AccentPreview.Background = new SolidColorBrush(_accentDraft);
        AccentHexText.Text = AccentTheme.HexText(_accentDraft);

        if (apply)
        {
            ThemeService.ApplyAccent(AccentTheme.CustomValue(_accentDraft));
        }
    }

    private void OnAccentDoneClick(object sender, RoutedEventArgs e) => AccentPopup.IsOpen = false;

    /// <summary>
    /// 取色面板收起时写回设置（点外面关掉也算选好了——面板里是即时预览，
    /// 没有「取消」这一说）。
    /// </summary>
    private void OnAccentPopupClosed(object? sender, EventArgs e)
    {
        if (!_accentReady)
        {
            return;
        }

        // 只打开看了一眼、没拖滑块：回到原来的设置（可能还是预设），
        // 别因为「点过自定义」就把预设悄悄改成一个同色的自定义色。
        if (!_accentCustomTouched)
        {
            ThemeService.ApplyAccent(AppServices.Instance.Settings.AccentColor);
            BuildAccentRow();
            return;
        }

        var value = AccentTheme.CustomValue(_accentDraft);
        var settings = AppServices.Instance.Settings;
        if (AccentTheme.Normalize(settings.AccentColor) != value)
        {
            settings.AccentColor = value;
            settings.Save();
            StatusText.Text = "已保存";
        }

        ThemeService.ApplyAccent(value);
        BuildAccentRow();
    }

    private void OnSettingChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        settings.AutoConnect = AutoConnectSwitch.IsChecked == true;
        settings.CloseToTray = TraySwitch.IsChecked == true;
        settings.ShowResolution = ResolutionSwitch.IsChecked == true;
        settings.ResumePlayback = ResumeSwitch.IsChecked == true;
        settings.PrefetchNextEpisode = PrefetchSwitch.IsChecked == true;
        settings.LibraryShuffle = ShuffleSwitch.IsChecked == true;
        settings.Danmaku = settings.EffectiveDanmaku
            .Clone(value => value.Enabled = DanmakuSwitch.IsChecked == true);
        settings.TraktEnabled = TraktEnabledSwitch.IsChecked == true;
        settings.StartPage = (StartPageBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "libraries";

        if (PageSizeBox.SelectedItem is ComboBoxItem { Content: string size } && int.TryParse(size, out var pageSize))
        {
            settings.PageSize = pageSize;
        }

        if (BufferSizeBox.SelectedItem is ComboBoxItem { Tag: string buffer }
            && int.TryParse(buffer, out var bufferMb))
        {
            settings.BufferSizeMb = bufferMb;
        }

        if (HdrPeakBox.SelectedItem is ComboBoxItem { Tag: string hdrPeak }
            && int.TryParse(hdrPeak, out var hdrPeakNits))
        {
            settings.HdrPeakNits = hdrPeakNits;
        }

        // 显卡选择：空串 = 自动。换卡 / 拔卡后由 VideoAdapters.Match 回退自动。
        // 下拉不可用（枚举为空 / 存的卡不在列表里）时它停在「自动」，
        // 这时不要覆盖原值，免得保存别的设置顺手把已选卡清掉。
        var adapter = (VideoAdapterBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "";
        if (!string.Equals(adapter, _loadedVideoAdapter, StringComparison.Ordinal))
        {
            settings.VideoAdapter = string.IsNullOrWhiteSpace(adapter) ? null : adapter;
            _loadedVideoAdapter = adapter;
        }

        settings.Save();
        StatusText.Text = "已保存";

        // 「关闭时最小化到托盘」开关：立刻让托盘图标跟着出现 / 消失。
        (Window.GetWindow(this) as MainWindow)?.SyncTrayIcon();

        // 播放窗还开着的话，亮度参考立刻生效；弹幕总开关同样即时同步。
        var danmakuChanged = ReferenceEquals(sender, DanmakuSwitch);
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplyHdrPeakFromSettings();
            if (danmakuChanged)
            {
                window.ApplyDanmakuSettings();
            }
        }
    }

    private void OnPlaybackVolumeChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        var value = (int)Math.Round(e.NewValue);
        PlaybackVolumeText.Text = $"{value}%";
        if (!_ready)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        if (settings.PlaybackVolume == value)
        {
            return;
        }

        settings.PlaybackVolume = value;
        ScheduleExtraSave();

        // 播放窗还开着就立刻跟着变，不用等下一次播放。
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplyVolumeFromSettings();
        }
    }

    /// <summary>
    /// 字幕样式：拖滑块时立刻同步给正在播的窗口，停手再写盘。
    /// 一次只改触发事件的那个字段——设置页不监听播放窗的按影片覆盖，
    /// 把整组值一起写回会拿旧值盖掉别处刚改好的项。
    /// </summary>
    private void OnSubtitleStyleSettingChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        UpdateSubtitleStyleSettingLabels();
        if (!_ready || _syncingSubtitleStyle)
        {
            return;
        }

        Func<SubtitleStyle, SubtitleStyle>? mutate = null;
        if (ReferenceEquals(sender, SubtitleScaleSettingSlider))
        {
            mutate = style => { style.Size = SubtitleScaleSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleOpacitySettingSlider))
        {
            mutate = style => { style.Opacity = SubtitleOpacitySettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitlePositionSettingSlider))
        {
            mutate = style => { style.Position = SubtitlePositionSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleOutlineSizeSettingSlider))
        {
            mutate = style => { style.OutlineSize = SubtitleOutlineSizeSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleShadowOffsetSettingSlider))
        {
            mutate = style => { style.ShadowOffset = SubtitleShadowOffsetSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleShadowSizeSettingSlider))
        {
            mutate = style => { style.ShadowSize = SubtitleShadowSizeSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SecondarySubtitleRatioSettingSlider))
        {
            mutate = style => { style.SecondaryRatio = SecondarySubtitleRatioSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SecondarySubtitlePositionSettingSlider))
        {
            mutate = style => { style.SecondaryPosition = SecondarySubtitlePositionSettingSlider.Value; return style; };
        }

        if (mutate is not null)
        {
            ApplySubtitleStyleChange(mutate);
        }
    }

    private void OnSubtitlePresetChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle)
        {
            return;
        }

        var preset = ReferenceEquals(sender, SubtitlePresetOutline)
            ? SubtitlePreset.Outline
            : ReferenceEquals(sender, SubtitlePresetShadow)
                ? SubtitlePreset.Shadow
                : SubtitlePreset.Default;
        ApplySubtitleStyleChange(style => style.Applying(preset));
        RefreshSubtitleStyleFromSettings();
    }

    private void OnSubtitleFontChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle ||
            SubtitleFontBox.SelectedItem is not ComboBoxItem { Tag: string id })
        {
            return;
        }

        ApplySubtitleStyleChange(style => { style.Font = id; return style; });
    }

    private void OnSubtitleSwitchChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle)
        {
            return;
        }

        if (ReferenceEquals(sender, SubtitleBoldSwitch))
        {
            ApplySubtitleStyleChange(style =>
            {
                style.Bold = SubtitleBoldSwitch.IsChecked == true;
                return style;
            });
        }
        else if (ReferenceEquals(sender, SubtitleAssOverrideSwitch))
        {
            ApplySubtitleStyleChange(style =>
            {
                style.AssOverride = SubtitleAssOverrideSwitch.IsChecked == true;
                return style;
            });
        }
    }

    private void OnSubtitleColorClick(object sender, RoutedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle ||
            sender is not Button { Tag: string tag })
        {
            return;
        }

        // Tag = "outline:#FF000000" / "shadow:#99000000"。
        var parts = tag.Split(':', 2);
        if (parts.Length != 2)
        {
            return;
        }

        var hex = parts[1];
        ApplySubtitleStyleChange(style =>
        {
            if (parts[0] == "outline")
            {
                style.OutlineColor = hex;
            }
            else
            {
                style.ShadowColor = hex;
            }

            return style;
        });
        RefreshSubtitleStyleFromSettings();
    }

    private void ApplySubtitleStyleChange(Func<SubtitleStyle, SubtitleStyle> mutate)
    {
        var settings = AppServices.Instance.Settings;
        settings.SubtitleStyle = mutate(settings.EffectiveSubtitleStyle).Normalized();
        ScheduleExtraSave();
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplySubtitleStyleFromSettings();
        }
    }

    /// <summary>用共享设置回填字幕样式（窗口重新激活时也走这里）。</summary>
    private void RefreshSubtitleStyleFromSettings()
    {
        if (SubtitleScaleSettingSlider is null)
        {
            return;
        }

        var style = AppServices.Instance.Settings.EffectiveSubtitleStyle;

        _syncingSubtitleStyle = true;
        try
        {
            SubtitleScaleSettingSlider.Value = style.Size;
            SubtitleOpacitySettingSlider.Value = style.Opacity;
            SubtitlePositionSettingSlider.Value = style.Position;
            SubtitleOutlineSizeSettingSlider.Value = style.OutlineSize;
            SubtitleShadowOffsetSettingSlider.Value = style.ShadowOffset;
            SubtitleShadowSizeSettingSlider.Value = style.ShadowSize;
            SecondarySubtitleRatioSettingSlider.Value = style.SecondaryRatio;
            SecondarySubtitlePositionSettingSlider.Value = style.SecondaryPosition;
            SubtitleBoldSwitch.IsChecked = style.Bold;
            SubtitleAssOverrideSwitch.IsChecked = style.AssOverride;
            SelectTag(SubtitleFontBox, style.Font);
            SubtitlePresetDefault.IsChecked = style.Preset == SubtitlePreset.Default;
            SubtitlePresetOutline.IsChecked = style.Preset == SubtitlePreset.Outline;
            SubtitlePresetShadow.IsChecked = style.Preset == SubtitlePreset.Shadow;
            RebuildSubtitleColorRow(SubtitleOutlineColorRow, SubtitleStyle.OutlinePalette,
                                    style.OutlineColor, "outline");
            RebuildSubtitleColorRow(SubtitleShadowColorRow, SubtitleStyle.ShadowPalette,
                                    style.ShadowColor, "shadow");
        }
        finally
        {
            _syncingSubtitleStyle = false;
        }

        UpdateSubtitleStyleSettingLabels();
    }

    private void RebuildSubtitleColorRow(StackPanel panel, IReadOnlyList<string> colors,
                                         string selected, string target)
    {
        panel.Children.Clear();
        foreach (var hex in colors)
        {
            if (!SubtitleStyle.TryParseColor(hex, out var argb))
            {
                continue;
            }

            var color = Color.FromArgb((byte)(argb >> 24), (byte)(argb >> 16),
                                       (byte)(argb >> 8), (byte)argb);
            var cell = new Grid { Width = 28, Height = 28 };
            cell.Children.Add(new Ellipse
            {
                Width = 20,
                Height = 20,
                Fill = new SolidColorBrush(color),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            });

            if (hex == selected)
            {
                cell.Children.Add(new Ellipse
                {
                    Width = 24,
                    Height = 24,
                    Stroke = (Brush)FindResource("TextBrush"),
                    StrokeThickness = 1,
                    Opacity = 0.45,
                });
                var luminance = 0.299 * color.R + 0.587 * color.G + 0.114 * color.B;
                cell.Children.Add(new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 9.5,
                    Foreground = new SolidColorBrush(luminance > 150 ? Colors.Black : Colors.White),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                });
            }

            var button = new Button
            {
                Content = cell,
                Style = (Style)FindResource("SwatchButton"),
                Tag = $"{target}:{hex}",
                ToolTip = hex,
            };
            button.Click += OnSubtitleColorClick;
            panel.Children.Add(button);
        }
    }

    private void UpdateSubtitleStyleSettingLabels()
    {
        if (SubtitleScaleSettingText is null || SubtitlePositionSettingText is null ||
            SubtitleOpacitySettingText is null || SubtitleOutlineSizeSettingText is null ||
            SubtitleShadowOffsetSettingText is null || SubtitleShadowSizeSettingText is null ||
            SecondarySubtitleRatioSettingText is null ||
            SecondarySubtitlePositionSettingText is null)
        {
            return;
        }

        SubtitleScaleSettingText.Text =
            $"{Math.Round(SubtitleScaleSettingSlider.Value * 100)}%";
        SubtitleOpacitySettingText.Text =
            $"{Math.Round(SubtitleOpacitySettingSlider.Value * 100)}%";
        SubtitlePositionSettingText.Text =
            $"{Math.Round(SubtitlePositionSettingSlider.Value)}";
        SubtitleOutlineSizeSettingText.Text =
            $"{SubtitleOutlineSizeSettingSlider.Value:0.#}";
        SubtitleShadowOffsetSettingText.Text =
            $"{SubtitleShadowOffsetSettingSlider.Value:0.#}";
        SubtitleShadowSizeSettingText.Text =
            $"{SubtitleShadowSizeSettingSlider.Value:0.#}";
        SecondarySubtitleRatioSettingText.Text =
            $"{Math.Round(SecondarySubtitleRatioSettingSlider.Value * 100)}%";
        SecondarySubtitlePositionSettingText.Text =
            $"{Math.Round(SecondarySubtitlePositionSettingSlider.Value)}";
    }

    /// <summary>恢复默认：预设默认、字号 100%、位置 100，辅字幕 80% / 90。</summary>
    private void OnResetSubtitleStyleSettingClick(object sender, RoutedEventArgs e)
    {
        var settings = AppServices.Instance.Settings;
        settings.SubtitleStyle = SubtitleStyle.Default;
        settings.SubtitleScale = 1;
        settings.SubtitlePosition = 100;
        settings.SecondarySubtitleRatio = 0.8;
        settings.SecondarySubtitlePosition = 90;
        settings.Save();

        RefreshSubtitleStyleFromSettings();
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplySubtitleStyleFromSettings();
        }

        StatusText.Text = "已保存";
    }

    /// <summary>弹幕 / 字幕的文本框：边输入边写回 settings.json，不依赖配色或分段切换。</summary>
    private void OnSettingTextChanged(object sender, TextChangedEventArgs e) => ScheduleExtraSave();

    /// <summary>
    /// 凭据框（SecretBox）用户输入：防抖写盘，和普通文本框同一节奏。
    /// 真实值由 SecretBox 自己的字段承载，切页清空显示层碰不到它，
    /// 所以不再需要 PasswordBox 时代的快照字典与焦点守卫。
    /// </summary>
    private void OnSecretValueChanged(object sender, RoutedEventArgs e) => ScheduleExtraSave();

    /// <summary>
    /// 输入时每个字符都写盘太频繁（而且写的是明文密码）：
    /// 停 500ms 再存一次，离开页面时补存。
    /// </summary>
    private void ScheduleExtraSave()
    {
        if (!_ready)
        {
            return;
        }

        _saveTimer.Stop();
        _saveTimer.Start();
    }

    private void SaveExtras()
    {
        if (!_ready)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var oldTmdbKey = settings.TmdbApiKey ?? "";
        settings.OpenSubtitlesApiKey = NullIfEmpty(SubtitleKeyBox.Value);
        settings.OpenSubtitlesUsername = NullIfEmpty(SubtitleUserBox.Text);
        settings.OpenSubtitlesPassword = NullIfEmpty(SubtitlePassBox.Value);
        settings.SubtitleLanguages = NullIfEmpty(SubtitleLangBox.Text);
        settings.TraktClientId = NullIfEmpty(TraktIdBox.Text);
        settings.TraktClientSecret = NullIfEmpty(TraktSecretBox.Value);
        settings.TmdbApiKey = NullIfEmpty(TmdbKeyBox.Value);
        settings.TmdbProxy = NullIfEmpty(TmdbProxyBox.Text);
        // 代理清空 = 直连，要存空串；存 null 下次加载会被默认代理补回来。
        settings.GithubProxy = GithubProxyBox.Text.Trim();
        settings.MoviePilotUrl = NullIfEmpty(MoviePilotUrlBox.Text);
        settings.MoviePilotToken = NullIfEmpty(MoviePilotTokenBox.Value);
        settings.Save();

        // Key 填上 / 清空后重抓一次：当天缓存里可能只有豆瓣，
        // 不重抓的话回到推荐页会以为 Key 没生效。
        if (string.IsNullOrEmpty(oldTmdbKey) != string.IsNullOrEmpty(settings.TmdbApiKey))
        {
            _ = DailyService.RefreshAsync(force: true);
        }

        RefreshExtrasHints();
        RefreshTraktState();
        StatusText.Text = "已保存";
    }

    private void EditScraper(object sender, RoutedEventArgs e) => ScrapePreferencesDialog.Global(this);

    private async void TestScraper(object sender, RoutedEventArgs e)
    {
        var button = (Button)sender;
        button.IsEnabled = false;
        ScrapeStatus.Text = "连接中…";
        try
        {
            await CloudCatalog.Call(new { op = "testTmdb", key = TmdbKeyBox.Value.Trim(), proxy = TmdbProxyBox.Text.Trim() });
            ScrapeStatus.Text = "TMDB 连接成功";
        }
        catch (Exception ex) { ScrapeStatus.Text = ex.Message; }
        finally { button.IsEnabled = true; }
    }

    /// <summary>MoviePilot 连通性自检：只发一个只读请求，不会真的订阅。</summary>
    private async void OnTestPilotClick(object sender, RoutedEventArgs e)
    {
        PilotStatusText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        PilotStatusText.Text = "正在连接…";

        try
        {
            var message = await DailyService.CheckPilotAsync(
                MoviePilotUrlBox.Text, MoviePilotTokenBox.Value);
            PilotStatusText.SetResourceReference(TextBlock.ForegroundProperty, "SuccessBrush");
            PilotStatusText.Text = message;
        }
        catch (Exception ex)
        {
            PilotStatusText.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
            PilotStatusText.Text = ex.Message;
        }
    }

    private void RefreshExtrasHints()
    {
        if (DanmakuHint is null || SubtitleHint is null)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        DanmakuHint.Text = DanmakuCredential.IsConfigured
            ? "已内置：内置源会按「剧名 + 集号」自动匹配。"
            : "这个构建没有内置弹幕凭据：内置源不会联网；自定义源不受影响。";

        var hasSubtitle = !string.IsNullOrWhiteSpace(settings.OpenSubtitlesApiKey);
        SubtitleHint.Text = hasSubtitle
            ? "已配置：播放页「更多 → 搜索字幕」会按当前剧集与语言去搜。"
            : "还没填 API Key：字幕搜索会提示缺什么，不会联网。";
    }

    // —— Trakt ——

    private void RefreshTraktState()
    {
        if (TraktStatusText is null)
        {
            return;
        }

        var client = TraktClient.Shared;
        var settings = AppServices.Instance.Settings;
        var loggedIn = client.IsLoggedIn;

        TraktCredentialPanel.Visibility = client.IsConfigured
            ? Visibility.Collapsed
            : Visibility.Visible;
        TraktConnectButton.IsEnabled = client.IsConfigured;
        TraktConnectButton.Visibility = loggedIn ? Visibility.Collapsed : Visibility.Visible;
        TraktLogoutButton.Visibility = loggedIn ? Visibility.Visible : Visibility.Collapsed;

        TraktStatusText.Text = loggedIn
            ? (string.IsNullOrWhiteSpace(settings.TraktUsername)
                ? "已连接"
                : $"已连接：{settings.TraktUsername}")
            : "未连接";

        TraktStatusHint.Text = loggedIn
            ? "播放时会按「剧名 + 集号」自动上报；电影按片名匹配。"
            : client.IsConfigured
                ? "点「连接 Trakt」，用设备码在网页上授权。"
                : "这个构建没有内置凭据：填了上面的 Client ID / Secret 才能连接。";

        TraktHint.Text = loggedIn
            ? "评分 / 收藏 / 待看也在详情页的「Trakt」按钮里。"
            : "";
    }

    private async void OnTraktConnectClick(object sender, RoutedEventArgs e)
    {
        var client = TraktClient.Shared;
        if (!client.IsConfigured)
        {
            RefreshTraktState();
            return;
        }

        _traktLogin?.Cancel();
        _traktLogin = new CancellationTokenSource();
        var token = _traktLogin.Token;

        try
        {
            var device = await client.StartDeviceLoginAsync(token);
            TraktDevicePanel.Visibility = Visibility.Visible;
            TraktDeviceCode.Text = device.UserCode;
            TraktStatusHint.Text = "等待在网页上确认…";
            TraktConnectButton.Visibility = Visibility.Collapsed;
            OpenUrl(device.VerificationUrl);

            var deadline = DateTime.UtcNow.AddSeconds(device.ExpiresIn);
            while (DateTime.UtcNow < deadline)
            {
                await Task.Delay(TimeSpan.FromSeconds(device.Interval), token);
                try
                {
                    await client.PollDeviceTokenAsync(device, token);
                    await client.FetchUsernameAsync(token);
                    TraktDevicePanel.Visibility = Visibility.Collapsed;
                    RefreshTraktState();
                    StatusText.Text = "已连接 Trakt";
                    return;
                }
                catch (TraktPendingException)
                {
                    // 还没确认，继续等。
                }
            }

            TraktDevicePanel.Visibility = Visibility.Collapsed;
            RefreshTraktState();
            TraktStatusHint.Text = "设备码过期了，重新连接一次";
        }
        catch (OperationCanceledException)
        {
            // 用户取消或离开页面。
        }
        catch (Exception ex)
        {
            TraktDevicePanel.Visibility = Visibility.Collapsed;
            RefreshTraktState();
            TraktStatusHint.Text = ex.Message;
        }
    }

    private async void OnTraktLogoutClick(object sender, RoutedEventArgs e)
    {
        _traktLogin?.Cancel();
        await TraktClient.Shared.LogoutAsync();
        TraktDevicePanel.Visibility = Visibility.Collapsed;
        RefreshTraktState();
        StatusText.Text = "已断开 Trakt";
    }

    private void OnTraktOpenActivateClick(object sender, RoutedEventArgs e) =>
        OpenUrl("https://trakt.tv/activate");

    private void OnTraktCancelClick(object sender, RoutedEventArgs e)
    {
        _traktLogin?.Cancel();
        TraktDevicePanel.Visibility = Visibility.Collapsed;
        RefreshTraktState();
    }

    private static void OpenUrl(string url)
    {
        try
        {
            System.Diagnostics.Process.Start(
                new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch (Exception)
        {
            // 打不开浏览器不影响流程：码还在界面上。
        }
    }

    private static string? NullIfEmpty(string text)
    {
        var value = text.Trim();
        return value.Length == 0 ? null : value;
    }

    private void OnManageSourcesClick(object sender, RoutedEventArgs e) =>
        (Window.GetWindow(this) as MainWindow)?.NavigateTo("sources");
}