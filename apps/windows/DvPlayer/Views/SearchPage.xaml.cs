using System.Collections.ObjectModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 聚合搜索页。查询词只有顶栏全局搜索框一个入口；本页负责范围
/// （全部 / 单个源 / 单个库 / 自定义聚合）、分页和最近搜索。
///
/// 去重、主源选择、失败源都由核心的 discover 做完：这里只把范围翻成
/// sources / libraries 两组 id，按 offset/limit 增量拉取。
/// </summary>
public partial class SearchPage : Page
{
    /// <summary>多个源同时连上时，每次都重搜一遍会把同一个查询打多次；合并成一次。</summary>
    private readonly DispatcherTimer _reconnectDebounce = new() { Interval = TimeSpan.FromMilliseconds(500) };

    /// <summary>源返回 meta.indexing=true 时后台轻步续爬并原地更新进度与结果。</summary>
    private readonly DispatcherTimer _indexRefreshTimer = new() { Interval = TimeSpan.FromMilliseconds(1200) };
    private const int MaxIndexRefreshAttempts = 30;
    private int _indexRefreshAttempts;
    private int? _lastIndexedCount;
    private bool _indexStalled;
    private bool _indexRefreshing;

    /// <summary>结果卡片：追加时只加新条目，不整块重设 ItemsSource。</summary>
    private readonly ObservableCollection<SearchCard> _cards = new();

    /// <summary>当前查询词：唯一来源是顶栏全局搜索框（页内不再有输入框）。</summary>
    private string _query = "";

    /// <summary>连点输入 / 换范围时只认最后一次查询的结果。</summary>
    private int _version;

    private int _total;
    private SearchMetaDto? _meta;
    private bool _more;
    private string? _nextCursor;
    private bool _loading;
    /// <summary>
    /// 数字分页的偏移量：按 limit 递增，不按展示条数。
    /// 核心按 offset / limit 还原页码；展示条数因跨源合并去重可能不是
    /// limit 的整数倍，拿它当 offset 会让核心算错页码、重复或跳过条目。
    /// </summary>
    private int _offset;

    /// <summary>范围条与聚合编辑器共用的库清单；连上源后惰性拉取。</summary>
    private List<ScopeLibrary> _libraries = new();
    private bool _librariesLoaded;

    /// <summary>最近搜索最多保留多少条。</summary>
    private const int HistoryLimit = 10;

    public SearchPage()
    {
        InitializeComponent();
        ResultGrid.ItemsSource = _cards;

        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
        _reconnectDebounce.Tick += OnReconnectDebounceTick;
        _indexRefreshTimer.Tick += OnIndexRefreshTick;

        // 上次的查询词：切页回来还在（重启不带，见 AppServices），OnLoaded 会接着搜一次。
        var saved = AppServices.Instance.Settings.SearchKeyword;
        if (!string.IsNullOrWhiteSpace(saved))
        {
            _query = saved;
        }

        // 截图回归：--search-text <关键词> 直接带一个查询进来。
        var args = Environment.GetCommandLineArgs();
        var index = Array.IndexOf(args, "--search-text");
        if (index >= 0 && index + 1 < args.Length)
        {
            _query = args[index + 1];
            // 顶栏框是唯一入口：截图路径也要让框里显示同一个词。
            AppServices.Instance.Settings.SearchKeyword = _query;
        }

        // 截图回归：--search-history-pick <词> 走「点历史标签」同一条路径；
        // --search-history-clear 走「清空」同一条路径。
        var pickIndex = Array.IndexOf(args, "--search-history-pick");
        if (pickIndex >= 0 && pickIndex + 1 < args.Length)
        {
            ApplyHistoryWord(args[pickIndex + 1]);
        }

        if (args.Contains("--search-history-clear"))
        {
            ClearHistory();
        }
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.ConnectionChanged += OnConnectionChanged;

        RefreshHistory();
        BuildScopeBar();
        _ = LoadScopesAsync();
        if (!string.IsNullOrWhiteSpace(_query))
        {
            _ = RunSearchAsync(_query);
        }
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        _reconnectDebounce.Stop();
        StopIndexRefresh();

        // 还没等到防抖就切页：把输入框里现在的词也留下。
        SaveKeyword(_query.Trim());
    }

    // ── 范围条 ─────────────────────────────────────────────────────────────

    /// <summary>库清单只拉一次；连上源 / 手动刷新时强制重拉。</summary>
    private async Task LoadScopesAsync(bool force = false)
    {
        if (_librariesLoaded && !force)
        {
            return;
        }

        try
        {
            _libraries = await ScopeCatalog.LibrariesAsync();
        }
        catch (Exception ex)
        {
            Trace.Write("search scope libraries failed: " + ex.Message);
            _libraries = new List<ScopeLibrary>();
        }

        _librariesLoaded = true;
        BuildScopeBar();
    }

    /// <summary>按设置重建范围条：全部 → 各源（带库下钻）→ 当前库 → 聚合。</summary>
    private void BuildScopeBar()
    {
        if (ScopeBar is null)
        {
            return;
        }

        ScopeBar.Children.Clear();
        var settings = AppServices.Instance.Settings;
        var scope = settings.SearchScope ??= new SearchScopeSelection();
        var crossing = !settings.DisableCrossSource;
        var plan = SearchScopes.Resolve(settings);

        if (crossing)
        {
            var all = Chip("所有媒体库", scope.Kind == SearchScopeKinds.All,
                () => SelectScope(new SearchScopeSelection()));
            all.ToolTip = "跨所有已连接的源搜索";
            ScopeBar.Children.Add(all);
        }

        foreach (var source in settings.Sources)
        {
            var active = scope.Kind switch
            {
                SearchScopeKinds.Source => scope.SourceId == source.Id,
                SearchScopeKinds.Library => scope.SourceId == source.Id,
                _ => !crossing && plan.Sources is [var only] && only == source.Id,
            };
            var libraries = _libraries.Where(item => item.SourceId == source.Id).ToList();
            var chip = SourceChip(source.Name, active,
                () => SelectScope(new SearchScopeSelection
                {
                    Kind = SearchScopeKinds.Source, SourceId = source.Id, Title = source.Name,
                }),
                libraries);
            chip.ToolTip = libraries.Count > 0 ? "点击搜整个源；箭头选择具体库" : null;
            ScopeBar.Children.Add(chip);
        }

        if (scope.Kind == SearchScopeKinds.Library)
        {
            var title = string.IsNullOrWhiteSpace(scope.Title) ? "当前库" : scope.Title!;
            var chip = Chip(title + "  ×", true, () => SelectScope(new SearchScopeSelection
            {
                Kind = SearchScopeKinds.Source,
                SourceId = scope.SourceId,
                Title = SearchScopes.SourceName(settings, scope.SourceId),
            }));
            chip.ToolTip = "回到整个源";
            ScopeBar.Children.Add(chip);
        }

        if (crossing)
        {
            foreach (var aggregate in settings.SearchAggregates)
            {
                var aggregateId = aggregate.Id;
                var active = scope.Kind == SearchScopeKinds.Aggregate && scope.AggregateId == aggregateId;
                var chip = Chip(aggregate.Name, active, () => SelectScope(new SearchScopeSelection
                {
                    Kind = SearchScopeKinds.Aggregate, AggregateId = aggregateId, Title = aggregate.Name,
                }));
                chip.ToolTip = "右键：编辑 / 排序 / 删除";
                chip.MouseRightButtonUp += (_, e) =>
                {
                    e.Handled = true;
                    ShowAggregateMenu(chip, aggregate);
                };
                ScopeBar.Children.Add(chip);
            }

            var add = Chip("+ 聚合", false, () => _ = ShowAggregateEditorAsync(null));
            add.ToolTip = "把几个源或库组合成一个搜索范围";
            ScopeBar.Children.Add(add);
        }
        else
        {
            var hint = new TextBlock
            {
                Text = "跨源聚合已关闭", FontSize = 12.5,
                Margin = new Thickness(4, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center,
            };
            hint.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
            ScopeBar.Children.Add(hint);
        }
    }

    private FontFamily IconFont => (FontFamily)FindResource("IconFont");

    private Border ChipCore(UIElement content, bool active)
    {
        var border = new Border
        {
            CornerRadius = new CornerRadius(9),
            Padding = new Thickness(12, 6, 12, 6),
            Margin = new Thickness(0, 0, 8, 0),
            Cursor = Cursors.Hand,
        };
        border.SetResourceReference(Border.BackgroundProperty, active ? "AccentSoftBrush" : "ChipBrush");
        border.Child = content;
        return border;
    }

    private TextBlock ChipLabel(string text, bool active)
    {
        var label = new TextBlock { Text = text, FontSize = 13.5, VerticalAlignment = VerticalAlignment.Center };
        label.SetResourceReference(TextBlock.ForegroundProperty, active ? "TextBrush" : "MutedBrush");
        return label;
    }

    private Border Chip(string text, bool active, Action click)
    {
        var chip = ChipCore(ChipLabel(text, active), active);
        chip.MouseLeftButtonUp += (_, _) => click();
        return chip;
    }

    /// <summary>源 chip：点名字搜整个源，点右侧箭头选它的库。</summary>
    private Border SourceChip(string text, bool active, Action click, List<ScopeLibrary> libraries)
    {
        var panel = new StackPanel { Orientation = Orientation.Horizontal };
        panel.Children.Add(ChipLabel(text, active));
        var chip = ChipCore(panel, active);
        chip.MouseLeftButtonUp += (_, _) => click();

        if (libraries.Count == 0)
        {
            return chip;
        }

        var chevron = ChipLabel("\uE70D", active);
        chevron.FontFamily = IconFont;
        chevron.FontSize = 9;
        chevron.Margin = new Thickness(6, 1, 0, 0);
        var host = new Border
        {
            Child = chevron,
            Padding = new Thickness(2, 1, 0, 1),
            Background = Brushes.Transparent,
            Cursor = Cursors.Hand,
        };
        host.MouseLeftButtonUp += (_, e) =>
        {
            // 箭头只开菜单：别把点击再冒泡成「搜整个源」。
            e.Handled = true;
            ShowLibraryMenu(chip, libraries);
        };
        panel.Children.Add(host);
        return chip;
    }

    private void ShowLibraryMenu(FrameworkElement anchor, List<ScopeLibrary> libraries)
    {
        var first = libraries[0];
        var menu = new ContextMenu { PlacementTarget = anchor, Placement = PlacementMode.Bottom };
        menu.SetResourceReference(FrameworkElement.StyleProperty, "DarkContextMenu");
        menu.Items.Add(ScopeMenuItem("整个源 · " + first.SourceName, () => SelectScope(new SearchScopeSelection
        {
            Kind = SearchScopeKinds.Source, SourceId = first.SourceId, Title = first.SourceName,
        })));
        foreach (var library in libraries)
        {
            var item = library;
            menu.Items.Add(ScopeMenuItem(item.Title + (item.Cloud ? "（网盘）" : ""), () =>
                SelectScope(new SearchScopeSelection
                {
                    Kind = SearchScopeKinds.Library,
                    SourceId = item.SourceId,
                    LibraryId = item.LibraryId,
                    Title = item.Title,
                })));
        }

        menu.IsOpen = true;
    }

    private void SelectScope(SearchScopeSelection selection)
    {
        var settings = AppServices.Instance.Settings;
        if (selection.Kind == SearchScopeKinds.Source && string.IsNullOrWhiteSpace(selection.Title))
        {
            selection.Title = SearchScopes.SourceName(settings, selection.SourceId);
        }

        settings.SearchScope = selection;
        settings.Save();
        BuildScopeBar();
        _ = RunSearchAsync(_query);
    }

    // ── 范围菜单（跨源开关 / 聚合）─────────────────────────────────────────

    private void OnScopeMenuClick(object sender, RoutedEventArgs e)
    {
        var settings = AppServices.Instance.Settings;
        var menu = new ContextMenu { PlacementTarget = sender as UIElement, Placement = PlacementMode.Bottom };
        menu.SetResourceReference(FrameworkElement.StyleProperty, "DarkContextMenu");

        var toggle = settings.DisableCrossSource ? "启用跨源聚合搜索" : "关闭跨源聚合搜索";
        menu.Items.Add(ScopeMenuItem(toggle, () =>
        {
            settings.DisableCrossSource = !settings.DisableCrossSource;
            settings.Save();
            BuildScopeBar();
            _ = RunSearchAsync(_query);
        }));
        menu.Items.Add(ScopeMenuItem("新建聚合…", () => _ = ShowAggregateEditorAsync(null)));
        menu.Items.Add(ScopeMenuItem("刷新媒体库清单", () =>
        {
            _librariesLoaded = false;
            _ = LoadScopesAsync();
        }));
        menu.IsOpen = true;
    }

    private void ShowAggregateMenu(FrameworkElement anchor, SearchAggregate aggregate)
    {
        var settings = AppServices.Instance.Settings;
        var menu = new ContextMenu { PlacementTarget = anchor, Placement = PlacementMode.Bottom };
        menu.SetResourceReference(FrameworkElement.StyleProperty, "DarkContextMenu");
        menu.Items.Add(ScopeMenuItem("编辑…", () => _ = ShowAggregateEditorAsync(aggregate)));
        menu.Items.Add(ScopeMenuItem("上移", () =>
        {
            SearchScopes.Move(settings, aggregate.Id, -1);
            settings.Save();
            BuildScopeBar();
        }));
        menu.Items.Add(ScopeMenuItem("下移", () =>
        {
            SearchScopes.Move(settings, aggregate.Id, 1);
            settings.Save();
            BuildScopeBar();
        }));
        menu.Items.Add(ScopeMenuItem("删除", () => DeleteAggregate(aggregate)));
        menu.IsOpen = true;
    }

    private static MenuItem ScopeMenuItem(string header, Action action)
    {
        var item = new MenuItem { Header = header };
        item.SetResourceReference(FrameworkElement.StyleProperty, "DarkMenuItem");
        item.Click += (_, _) => action();
        return item;
    }

    private void DeleteAggregate(SearchAggregate aggregate)
    {
        var settings = AppServices.Instance.Settings;
        settings.SearchAggregates.RemoveAll(item => item.Id == aggregate.Id);
        if (settings.SearchScope is { Kind: SearchScopeKinds.Aggregate } scope &&
            scope.AggregateId == aggregate.Id)
        {
            settings.SearchScope = new SearchScopeSelection();
        }

        settings.Save();
        BuildScopeBar();
        _ = RunSearchAsync(_query);
    }

    /// <summary>聚合编辑器：名称 + 成员勾选；成员只记源 / 库引用，不复制数据。</summary>
    private async Task ShowAggregateEditorAsync(SearchAggregate? existing)
    {
        await LoadScopesAsync().ConfigureAwait(true);

        var settings = AppServices.Instance.Settings;
        var aggregates = settings.SearchAggregates ??= new List<SearchAggregate>();
        var aggregate = existing ?? new SearchAggregate
        {
            Id = SearchScopes.NewAggregateId(aggregates),
            Name = "",
            Members = new List<SearchScopeMember>(),
        };
        var creating = existing is null;

        var panel = new StackPanel { Width = 440 };
        panel.Children.Add(CloudCatalog.Muted("名称"));
        var name = new TextBox
        {
            Text = aggregate.Name,
            Margin = new Thickness(0, 6, 0, 14),
            Padding = new Thickness(10, 7, 10, 7),
            BorderThickness = new Thickness(1),
        };
        name.SetResourceReference(Control.BackgroundProperty, "ChipBrush");
        name.SetResourceReference(Control.ForegroundProperty, "TextBrush");
        name.SetResourceReference(Control.BorderBrushProperty, "HairlineBrush");
        panel.Children.Add(name);

        panel.Children.Add(CloudCatalog.Muted("包含的库（勾「整个源」表示该源的全部库）"));
        var rows = new List<(CheckBox Box, SearchScopeMember Member)>();
        foreach (var source in settings.Sources)
        {
            var whole = new SearchScopeMember { SourceId = source.Id, Title = "整个源" };
            rows.Add((MemberCheck(source.Name + " · 整个源", whole, aggregate, 0), whole));
            foreach (var library in _libraries.Where(item => item.SourceId == source.Id))
            {
                var member = new SearchScopeMember
                {
                    SourceId = source.Id, LibraryId = library.LibraryId, Title = library.Title,
                };
                rows.Add((MemberCheck(
                    "库 · " + library.Title + (library.Cloud ? "（网盘）" : ""), member, aggregate, 18), member));
            }
        }

        if (rows.Count == 0)
        {
            panel.Children.Add(CloudCatalog.Faint("还没有连接媒体源"));
        }
        else
        {
            foreach (var row in rows)
            {
                panel.Children.Add(row.Box);
            }
        }

        var hint = new TextBlock { FontSize = 12.5, Margin = new Thickness(0, 10, 0, 0), Visibility = Visibility.Collapsed };
        hint.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
        panel.Children.Add(hint);

        Window? window = null;
        var footer = new Grid { Margin = new Thickness(0, 16, 0, 0) };
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        if (!creating)
        {
            var delete = DialogButton("删除", false);
            delete.HorizontalAlignment = HorizontalAlignment.Left;
            delete.Margin = new Thickness(0);
            delete.SetResourceReference(Control.ForegroundProperty, "DangerBrush");
            delete.Click += (_, _) =>
            {
                DeleteAggregate(aggregate);
                window?.Close();
            };
            footer.Children.Add(delete);
        }

        var right = new StackPanel { Orientation = Orientation.Horizontal };
        var cancel = DialogButton("取消", false);
        cancel.Click += (_, _) => window?.Close();
        right.Children.Add(cancel);
        var save = DialogButton("保存", true);
        save.Click += (_, _) =>
        {
            var title = name.Text.Trim();
            var members = rows.Where(row => row.Box.IsChecked == true).Select(row => row.Member).ToList();
            if (title.Length == 0)
            {
                hint.Text = "先给这个聚合起个名字";
                hint.Visibility = Visibility.Visible;
                name.Focus();
                return;
            }

            if (members.Count == 0)
            {
                hint.Text = "至少勾一个库或源";
                hint.Visibility = Visibility.Visible;
                return;
            }

            aggregate.Name = title;
            aggregate.Members = members;
            if (creating)
            {
                aggregates.Add(aggregate);
            }

            settings.Save();
            window?.Close();
            SelectScope(new SearchScopeSelection
            {
                Kind = SearchScopeKinds.Aggregate, AggregateId = aggregate.Id, Title = aggregate.Name,
            });
        };
        right.Children.Add(save);
        Grid.SetColumn(right, 1);
        footer.Children.Add(right);
        panel.Children.Add(footer);

        window = CloudCatalog.Dialog(this, creating ? "新建聚合" : "编辑聚合", panel, 500);
        window.ShowDialog();
    }

    private static CheckBox MemberCheck(string text, SearchScopeMember member, SearchAggregate aggregate, double indent)
    {
        var box = new CheckBox
        {
            Content = text,
            FontSize = 12.5,
            Margin = new Thickness(indent, 3, 0, 3),
            IsChecked = aggregate.Members.Any(item =>
                item.SourceId == member.SourceId && item.LibraryId == member.LibraryId),
            Tag = member,
        };
        box.SetResourceReference(Control.ForegroundProperty, "TextBrush");
        return box;
    }

    private static Button DialogButton(string text, bool primary)
    {
        var button = new Button { Content = text, MinWidth = 84, Margin = new Thickness(8, 0, 0, 0) };
        button.SetResourceReference(FrameworkElement.StyleProperty, primary ? "AccentButton" : "GhostButton");
        return button;
    }

    // ── 查询 ───────────────────────────────────────────────────────────────

    /// <summary>源重连后索引整个作废，下一次搜索重新拉。</summary>
    private void OnConnectionChanged(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(() =>
        {
            // 启动时每个源连上都会触发一次；合并成一轮，只重搜最后一次。
            _reconnectDebounce.Stop();
            _reconnectDebounce.Start();
        });

    private void OnReconnectDebounceTick(object? sender, EventArgs e)
    {
        _reconnectDebounce.Stop();
        _librariesLoaded = false;
        _ = LoadScopesAsync(true);

        var scope = AppServices.Instance.Settings.SearchScope;
        if (!string.IsNullOrWhiteSpace(_query) || scope?.Kind is not (null or SearchScopeKinds.All))
        {
            _ = RunSearchAsync(_query);
        }
    }

    /// <summary>查询词落盘：切页 / 重启后搜索框和结果都能接着上次。</summary>
    private static void SaveKeyword(string query)
    {
        var settings = AppServices.Instance.Settings;
        if ((settings.SearchKeyword ?? "") == query)
        {
            return;
        }

        settings.SearchKeyword = query;
        settings.Save();
    }

    /// <summary>状态行：空文本时整行收起，别把下面的「最近搜索」推远。</summary>
    private void SetStatus(string text)
    {
        StatusText.Text = text;
        StatusText.Visibility = string.IsNullOrEmpty(text)
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private void SetResultStatus(bool browsing, List<string> errors)
    {
        // 未知总数（负数 / 0 占位）不画成真实计数；只有明确大于已加载条数才显示分母。
        var count = _more && _total > _cards.Count
            ? $"{_cards.Count} / {_total}"
            : _cards.Count.ToString();
        var text = browsing ? $"浏览 · {count} 个结果" : $"{count} 个结果";
        if (_meta?.IndexedCount is >= 0)
        {
            text += $" · 已索引 {_meta.IndexedCount}";
            if (_meta.TotalCount is >= 0) text += $" / {_meta.TotalCount}";
        }
        if (_meta?.Indexing == true) text += _indexStalled ? " · 索引未完成" : " · 正在更新索引";
        if (_meta?.Degraded == true) text += " · 搜索结果可能不完整";
        if (errors.Count > 0)
        {
            text += $" · {errors.Count} 个源没响应";
        }

        SetStatus(text);
        StatusText.ToolTip = errors.Count > 0 ? string.Join("\n", errors) : null;
    }

    /// <summary>把落盘的最近搜索刷到标题下方（只在空态显示）。</summary>
    private void RefreshHistory()
    {
        var settings = AppServices.Instance.Settings;
        var history = settings.SearchHistory ??= new List<string>();
        HistoryItems.ItemsSource = null;
        if (history.Count == 0 || EmptyState.Visibility != Visibility.Visible)
        {
            HistoryPanel.Visibility = Visibility.Collapsed;
            return;
        }

        HistoryItems.ItemsSource = history.ToList();
        HistoryPanel.Visibility = Visibility.Visible;
    }

    /// <summary>记住这次查询：最新在前、忽略大小写去重、最多 10 条。</summary>
    private void RememberKeyword(string query)
    {
        if (string.IsNullOrWhiteSpace(query))
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var history = settings.SearchHistory ??= new List<string>();
        if (history.Count > 0 &&
            string.Equals(history[0], query, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        history.RemoveAll(item =>
            string.Equals(item, query, StringComparison.OrdinalIgnoreCase));
        history.Insert(0, query);
        if (history.Count > HistoryLimit)
        {
            history.RemoveRange(HistoryLimit, history.Count - HistoryLimit);
        }

        settings.Save();
        RefreshHistory();
    }

    /// <summary>点历史标签：填回搜索框并立刻搜，不再等防抖。</summary>
    private void OnHistoryClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string word })
        {
            ApplyHistoryWord(word);
        }
    }

    /// <summary>历史标签与 <c>--search-history-pick</c> 共用的一条路径。</summary>
    private void ApplyHistoryWord(string word)
    {
        if (string.IsNullOrWhiteSpace(word))
        {
            return;
        }

        _query = word;
        // 查询词只有顶栏搜索框一个入口：点历史标签也要把它回填过去。
        if (Window.GetWindow(this) is MainWindow main)
        {
            main.SetGlobalSearchText(word);
        }
        _ = RunSearchAsync(word);
    }

    /// <summary>顶栏全局搜索在本页已打开时转来的词：直接搜（空词也要清结果）。</summary>
    public void ApplyExternalQuery(string query)
    {
        _query = query ?? "";
        _ = RunSearchAsync(_query);
    }

    private void OnClearHistory(object sender, MouseButtonEventArgs e) => ClearHistory();

    /// <summary>「清空」与 <c>--search-history-clear</c> 共用的一条路径。</summary>
    private void ClearHistory()
    {
        var settings = AppServices.Instance.Settings;
        if (settings.SearchHistory is not { Count: > 0 })
        {
            return;
        }

        settings.SearchHistory.Clear();
        settings.Save();
        RefreshHistory();
    }

    private void OnLoadMoreClick(object sender, RoutedEventArgs e)
    {
        if (!_loading)
        {
            _ = RunSearchAsync(_query, append: true);
        }
    }

    private async Task RunSearchAsync(string raw, bool append = false)
    {
        var query = raw.Trim();
        _query = query;

        if (append)
        {
            if (_loading || !_more)
            {
                return;
            }
        }
        else
        {
            _version++;
            StopIndexRefresh();
            _lastIndexedCount = null;
            _indexStalled = false;
            _loading = false;
            _cards.Clear();
            _total = 0;
            _meta = null;
            _more = false;
            _nextCursor = null;
            _offset = 0;
            LoadMoreButton.Visibility = Visibility.Collapsed;
        }

        var version = _version;
        SaveKeyword(query);
        if (!append)
        {
            RememberKeyword(query);
        }

        var services = AppServices.Instance;
        var settings = services.Settings;
        var plan = SearchScopes.Resolve(settings);
        var browsing = query.Length == 0;

        if (!services.IsConnected)
        {
            ShowEmpty("还没有连接媒体源", "先去「媒体源」添加一个");
            SetStatus("");
            return;
        }

        if (plan.Empty)
        {
            ShowEmpty("这个范围里还没有可用的库", "换个范围，或先在「媒体源」里添加库");
            SetStatus("");
            return;
        }

        if (browsing && settings.SearchScope?.Kind == SearchScopeKinds.All && !settings.DisableCrossSource)
        {
            // 「所有媒体库」的空查询不预拉全库：保持空态 + 最近搜索。
            ShowEmpty("搜索「所有媒体库」中的内容", "输入片名、剧名或关键词");
            SetStatus("");
            return;
        }

        _loading = true;
        SetStatus(browsing ? "正在读取媒体库…" : "正在搜索…");
        try
        {
            var core = services.Core;
            if (core is null)
            {
                ShowEmpty("还没有连接媒体源", "先去「媒体源」添加一个");
                SetStatus("");
                return;
            }

            var cursor = append ? _nextCursor : null;
            var limit = Math.Max(1, settings.PageSize);
            var offset = append && cursor == null ? _offset : 0;
            var result = await Task.Run(() =>
                core.Discover(query, plan.Sources, plan.Libraries, offset, limit, cursor: cursor)).ConfigureAwait(true);
            if (version != _version)
            {
                return;
            }

            if (!result.Ok || result.Data is null)
            {
                var error = result.Error ?? "共享核心没有返回结果";
                ShowEmpty("搜索失败", error);
                SetStatus("搜索失败：" + error);
                StatusText.ToolTip = null;
                return;
            }

            var data = result.Data;
            var items = data.Items ?? new List<MediaItemDto>();
            var errors = data.Errors ?? new List<string>();
            var mapped = items.Select(CreateCard).ToList();
            foreach (var card in mapped)
            {
                _cards.Add(card);
            }

            _total = data.Total;
            _meta = data.Meta ?? _meta;
            _nextCursor = data.NextCursor;
            _more = data.More && mapped.Count > 0;
            // 游标分页时核心按游标续页，offset 归零；数字分页按 limit 推进，
            // 保证 offset / limit 始终得到正确的页码。
            _offset = cursor is not null ? 0 : offset + limit;

            if (_cards.Count == 0)
            {
                ShowEmpty(
                    browsing ? "这个范围里还没有内容" : $"没有找到「{query}」",
                    browsing ? "换个范围，或先在「媒体源」里扫描这个库" : "试试剧名或更短的关键词");
                SetResultStatus(browsing, errors);
                if (!append)
                {
                    ScheduleIndexRefreshIfNeeded(browsing);
                }
                return;
            }

            EmptyState.Visibility = Visibility.Collapsed;
            ResultScroll.Visibility = Visibility.Visible;
            LoadMoreButton.Visibility = _more ? Visibility.Visible : Visibility.Collapsed;
            RefreshHistory();
            SetResultStatus(browsing, errors);
            if (!append)
            {
                ScheduleIndexRefreshIfNeeded(browsing);
            }

            await Task.WhenAll(mapped.Select(card => card.ApplyPosterAsync(card.PosterPath)));
        }
        catch (Exception ex)
        {
            if (version == _version)
            {
                SetStatus("搜索失败：" + ex.Message);
            }
        }
        finally
        {
            if (version == _version)
            {
                _loading = false;
            }
        }
    }

    private void StopIndexRefresh()
    {
        _indexRefreshTimer.Stop();
        _indexRefreshAttempts = 0;
        _indexRefreshing = false;
    }

    private void ScheduleIndexRefreshIfNeeded(bool browsing)
    {
        if (browsing || _meta?.Indexing != true || _indexStalled || _indexRefreshing)
        {
            _indexRefreshTimer.Stop();
            return;
        }

        if (_indexRefreshAttempts >= MaxIndexRefreshAttempts)
        {
            _indexRefreshTimer.Stop();
            _indexStalled = true;
            SetResultStatus(false, new List<string>());
            return;
        }

        _lastIndexedCount = _meta.IndexedCount;
        _indexRefreshTimer.Stop();
        _indexRefreshTimer.Start();
    }

    private async void OnIndexRefreshTick(object? sender, EventArgs e)
    {
        _indexRefreshTimer.Stop();
        if (_loading || _indexRefreshing || _meta?.Indexing != true || _indexStalled)
        {
            return;
        }

        var query = _query.Trim();
        if (query.Length == 0)
        {
            return;
        }

        var services = AppServices.Instance;
        var core = services.Core;
        if (!services.IsConnected || core is null)
        {
            return;
        }

        var version = _version;
        var prevIndexed = _lastIndexedCount;
        var settings = services.Settings;
        var plan = SearchScopes.Resolve(settings);
        var limit = Math.Max(1, settings.PageSize);
        _indexRefreshing = true;
        _indexRefreshAttempts++;
        try
        {
            var result = await Task.Run(() =>
                core.Discover(query, plan.Sources, plan.Libraries, 0, limit, cursor: null)).ConfigureAwait(true);
            if (version != _version)
            {
                return;
            }

            if (!result.Ok || result.Data is null)
            {
                _indexStalled = true;
                SetResultStatus(false, new List<string>());
                return;
            }

            var data = result.Data;
            var items = data.Items ?? new List<MediaItemDto>();
            var errors = data.Errors ?? new List<string>();
            _meta = data.Meta ?? _meta;
            _total = data.Total;
            _nextCursor = data.NextCursor;
            _more = data.More && items.Count > 0;

            var existingIds = _cards.Select(c => c.Id).ToHashSet(StringComparer.Ordinal);
            var added = new List<SearchCard>();
            if (items.Count > 0 && (items.Count != _cards.Count || items.Any(it => !existingIds.Contains(it.Id))))
            {
                _cards.Clear();
                foreach (var item in items)
                {
                    var card = CreateCard(item);
                    _cards.Add(card);
                    added.Add(card);
                }
                EmptyState.Visibility = Visibility.Collapsed;
                ResultScroll.Visibility = Visibility.Visible;
                LoadMoreButton.Visibility = _more ? Visibility.Visible : Visibility.Collapsed;
            }

            var nextIndexed = _meta?.IndexedCount;
            if (_meta?.Indexing == true && prevIndexed is >= 0 && nextIndexed is >= 0 && nextIndexed <= prevIndexed)
            {
                _indexStalled = true;
            }
            else if (nextIndexed is >= 0 && prevIndexed is >= 0 && nextIndexed > prevIndexed)
            {
                _lastIndexedCount = nextIndexed;
            }

            SetResultStatus(false, errors);
            if (added.Count > 0)
            {
                await Task.WhenAll(added.Select(card => card.ApplyPosterAsync(card.PosterPath)));
            }
        }
        catch
        {
            if (version == _version)
            {
                _indexStalled = true;
                SetResultStatus(false, new List<string>());
            }
        }
        finally
        {
            if (version == _version)
            {
                _indexRefreshing = false;
                if (_meta?.Indexing == true && !_indexStalled)
                {
                    ScheduleIndexRefreshIfNeeded(false);
                }
            }
        }
    }

    private static SearchCard CreateCard(MediaItemDto item)
    {
        var title = item.Title;
        var resolution = DisplayResolution.Readable(item.Resolution);
        var showResolution = AppServices.Instance.Settings.ShowResolution;
        var badge = showResolution && !string.IsNullOrEmpty(resolution) ? resolution! : "";
        var card = new SearchCard
        {
            Id = item.Id,
            Kind = item.Kind,
            Title = MediaText.Clean(title),
            Sub = MediaText.Describe(item),
            Badge = badge,
            PosterPath = item.PosterPath,
            Initial = Palette.InitialOf(title),
            BadgeVisibility = badge.Length > 0 ? Visibility.Visible : Visibility.Collapsed,
            Sources = item.Sources ?? new List<ItemSourceDto>(),
        };
        card.UseGradient(item.Id + title);
        return card;
    }

    private void ShowEmpty(string title, string hint)
    {
        EmptyTitle.Text = title;
        EmptyHint.Text = hint;
        EmptyState.Visibility = Visibility.Visible;
        ResultScroll.Visibility = Visibility.Collapsed;
        LoadMoreButton.Visibility = Visibility.Collapsed;
        RefreshHistory();
    }

    /// <summary>
    /// 搜索结果一律进详情：单集 / 电影也在详情页里播，
    /// 只有「继续观看」这类带进度的地方才直接续播。
    /// </summary>
    private void OnCardClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: SearchCard card } ||
            string.IsNullOrEmpty(card.Id))
        {
            return;
        }

        // 多来源不在这里选：进详情页的「资源」里切。
        NavigationService?.Navigate(new SeriesPage(card.Id));
    }

    private sealed class SearchCard : CardVisual
    {
        private List<ItemSourceDto> _sources = new();

        public string Id { get; init; } = "";
        public string Kind { get; init; } = "";
        public string Title { get; init; } = "";
        public string Sub { get; init; } = "";
        public string Badge { get; init; } = "";
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }
        public Visibility BadgeVisibility { get; init; } = Visibility.Collapsed;

        /// <summary>同一部片的所有来源；只有聚合搜索会填。</summary>
        public List<ItemSourceDto> Sources
        {
            get => _sources;
            init => _sources = value ?? new List<ItemSourceDto>();
        }

        public string SourcesBadge => $"{Sources.Count} 源";

        public Visibility SourcesVisibility =>
            Sources.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
    }
}
