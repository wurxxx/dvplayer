using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;
using DvPlayer.Controls;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 推荐详情页：媒体源里没有的条目，先用豆瓣 / TMDB 的资料看清楚，
/// 再在页面上决定要不要推到 MoviePilot 订阅。
///
/// 结构和媒体详情页（SeriesPage）一致：大图 + 信息叠加，下面是简介、
/// 演职人员、链接。区别只在数据来源和动作：这里没有播放，只有「添加订阅」。
/// </summary>
public partial class DailyDetailPage : Page, ITopBarScrollAware
{
    private readonly DailyItem _item;
    private string? _doubanUrl;
    private string? _tmdbUrl;
    private string? _imdbUrl;

    /// <summary>
    /// 顶栏底色滚动感知：和媒体详情页同一套——hero（HeroRoot，
    /// 最小 470）滚过一大半才让外壳显顶栏半透明底色，滚回顶部再淡出。
    /// </summary>
    private readonly TopBarScrollBand _topBarBand;

    /// <inheritdoc />
    public event Action<bool>? TopBarBackgroundVisibilityChanged
    {
        add { _topBarBand.VisibilityChanged += value; }
        remove { _topBarBand.VisibilityChanged -= value; }
    }

    /// <inheritdoc />
    public event Action? ScrollActivity
    {
        add { _topBarBand.ScrollActivity += value; }
        remove { _topBarBand.ScrollActivity -= value; }
    }

    /// <inheritdoc />
    public bool SyncTopBarBackgroundState() => _topBarBand.Sync();

    public DailyDetailPage(DailyItem item)
    {
        InitializeComponent();
        _item = item;
        // 顶栏底色滚动感知：hero 滚过一大半（阈值见
        // TopBarScrollBand.ThresholdRatio）就让外壳淡入顶栏半透明底色。
        _topBarBand = new TopBarScrollBand(PageScroll, () => HeroRoot.ActualHeight);
        _topBarBand.Attach();
        // 窗口改尺寸 hero 高度可能跟着变：阈值重判。
        PageScroll.SizeChanged += (_, _) => _topBarBand.Reevaluate();
        Loaded += OnLoaded;
        KeyDown += OnKeyDown;
    }

    /// <summary>
    /// 出详情转场会把本页换亲进覆盖层继续淡出；换亲会重新触发 Loaded，
    /// 而本页数据早已就绪，置位后 OnLoaded 跳过这次多余的重载。
    /// </summary>
    internal bool SuppressReload { get; set; }

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        if (SuppressReload)
        {
            SuppressReload = false;
            return;
        }

        // 列表里已有的信息先铺上，接口回来再补全。
        Fill(DailyService.BaseInfo(_item));
        SubscribeHintText.Text = BuildHint();
        UpdateSubscribeState();
        // 详情回来前先把列表里已有的横版图铺上，空档期不露灰底。
        _ = ApplyInitialBackdropAsync(_item);
        // 预告片抓取与详情并行：豆瓣搜索只要中文标题 + 年份，列表里就有。
        var trailerTask = TrailerService.LoadAsync(_item, DailyService.BaseInfo(_item));

        var (info, error) = await DailyService.LoadDetailAsync(_item);
        Fill(info);
        await ApplyImagesAsync(info);
        LoadingText.Visibility = Visibility.Collapsed;
        FillTrailers(await trailerTask, info);

        if (!string.IsNullOrWhiteSpace(error))
        {
            NoticeText.Text = "豆瓣 / TMDB 资料没取全：" + error;
            NoticeText.Visibility = Visibility.Visible;
        }

        UpdateSubscribeState();
    }

    // MARK: - 填充

    private void Fill(DailyDetailInfo info)
    {
        SourceText.Text = _item.Trend;
        TitleText.Text = info.Title;

        var original = info.OriginalTitle ?? "";
        OriginalTitleText.Text = original;
        OriginalTitleText.Visibility = original.Length > 0
                                       && !string.Equals(original, info.Title, StringComparison.Ordinal)
            ? Visibility.Visible
            : Visibility.Collapsed;

        MetaText.Text = BuildMeta(info);

        var rating = BuildRating(info);
        RatingText.Text = rating;
        RatingText.Visibility = rating.Length > 0 ? Visibility.Visible : Visibility.Collapsed;

        BuildTags(info);

        // 简介只在下面完整显示一份，顶部不重复截断。
        var overview = info.Overview ?? "";
        IntroText.Text = overview;
        IntroSection.Visibility = overview.Length > 0 ? Visibility.Visible : Visibility.Collapsed;

        PeopleList.Children.Clear();
        AddPeopleRow("导演", info.Directors, first: true);
        AddPeopleRow("主演", info.Cast, first: info.Directors.Count == 0);
        PeopleSection.Visibility = info.Directors.Count > 0 || info.Cast.Count > 0
            ? Visibility.Visible
            : Visibility.Collapsed;

        // 没有横版图（豆瓣）才摆竖版海报；有横版图时背景已经够清楚。
        PosterCard.Visibility = string.IsNullOrWhiteSpace(info.BackdropUrl)
                                && !string.IsNullOrWhiteSpace(info.PosterUrl)
            ? Visibility.Visible
            : Visibility.Collapsed;

        _doubanUrl = info.DoubanUrl;
        _tmdbUrl = info.TmdbUrl;
        _imdbUrl = info.ImdbUrl;
        DoubanButton.Visibility = string.IsNullOrWhiteSpace(_doubanUrl)
            ? Visibility.Collapsed
            : Visibility.Visible;
        TmdbButton.Visibility = string.IsNullOrWhiteSpace(_tmdbUrl)
            ? Visibility.Collapsed
            : Visibility.Visible;
        ImdbButton.Visibility = string.IsNullOrWhiteSpace(_imdbUrl)
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private static string BuildMeta(DailyDetailInfo info)
    {
        var parts = new List<string>();
        if (info.Year is { } year)
        {
            parts.Add(year.ToString());
        }

        if (info.Countries.Count > 0)
        {
            parts.Add(string.Join(" / ", info.Countries.Take(2)));
        }

        if (!string.IsNullOrWhiteSpace(info.Runtime))
        {
            parts.Add(info.Runtime);
        }

        if (info.Episodes is > 0)
        {
            parts.Add($"共 {info.Episodes} 集");
        }

        return string.Join(" · ", parts);
    }

    private static string BuildRating(DailyDetailInfo info)
    {
        if (info.Rating is not > 0)
        {
            return "";
        }

        var text = $"{info.Rating.Value:0.0} 分";
        if (info.RatingCount is { } count && count >= 100)
        {
            text += count >= 10000
                ? $" · {count / 10000.0:0.0} 万人评价"
                : $" · {count}人评价";
        }

        return text;
    }

    private static SolidColorBrush WhiteText(byte alpha) =>
        new(Color.FromArgb(alpha, 0xFF, 0xFF, 0xFF));

    private void BuildTags(DailyDetailInfo info)
    {
        var tags = new List<string> { info.IsSeries ? "剧集" : "电影" };
        tags.AddRange(info.Genres.Take(3));

        TagBar.Children.Clear();
        foreach (var tag in tags)
        {
            // 标签压在 hero 图上：白字 + 白 20% 底（和详情页一致）。
            var text = new TextBlock { Text = tag, FontSize = 11.5, Foreground = WhiteText(0xF2) };

            var chip = new Border
            {
                CornerRadius = new CornerRadius(6),
                Padding = new Thickness(8, 3, 8, 3),
                Margin = new Thickness(0, 0, 6, 0),
                Child = text,
                Background = WhiteText(0x33),
            };
            TagBar.Children.Add(chip);
        }
    }

    private void AddPeopleRow(string label, List<string> names, bool first)
    {
        if (names.Count == 0)
        {
            return;
        }

        var row = new Grid { Margin = new Thickness(0, first ? 0 : 8, 0, 0) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(44) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var labelBlock = new TextBlock
        {
            Text = label,
            FontSize = 12.5,
            Foreground = (Brush)FindResource("FaintBrush"),
            VerticalAlignment = VerticalAlignment.Top,
            Margin = new Thickness(0, 3, 0, 0),
        };

        var namesBlock = new TextBlock
        {
            Text = string.Join(" / ", names),
            FontSize = 13.5,
            Foreground = (Brush)FindResource("MutedBrush"),
            TextWrapping = TextWrapping.Wrap,
            LineHeight = 20,
        };
        Grid.SetColumn(namesBlock, 1);

        row.Children.Add(labelBlock);
        row.Children.Add(namesBlock);
        PeopleList.Children.Add(row);
    }

    // MARK: - 图片

    private async Task ApplyImagesAsync(DailyDetailInfo info)
    {
        // 有横版图就用横版图；豆瓣只给海报，拿海报放大模糊当背景。
        if (!string.IsNullOrWhiteSpace(info.BackdropUrl))
        {
            var bitmap = await DailyService.LoadImageAsync(info.BackdropUrl);
            if (bitmap is not null)
            {
                BackdropBrush.Background = new ImageBrush(bitmap) { Stretch = Stretch.UniformToFill };
                BackdropBlur.Visibility = Visibility.Collapsed;
                return;
            }
        }

        if (!string.IsNullOrWhiteSpace(info.PosterUrl))
        {
            var bitmap = await DailyService.LoadImageAsync(info.PosterUrl);
            if (bitmap is not null)
            {
                var brush = new ImageBrush(bitmap) { Stretch = Stretch.UniformToFill };
                brush.Freeze();
                BackdropBlur.Background = brush;
                // 竖版海报放大当背景：背景只做氛围，主体交给左边那张清楚的海报。
                if (BackdropBlur.Effect is BlurEffect blur)
                {
                    blur.Radius = 46;
                }

                BackdropBlur.Opacity = 0.72;
                BackdropBlur.Visibility = Visibility.Visible;
                PosterCard.Background = brush;
            }
        }
    }

    // MARK: - 预告片

    /// 预告片区块填充：豆瓣列表横滑卡片；豆瓣没有时回退 YouTube 外链按钮。
    private void FillTrailers(TrailerService.LoadResult? result, DailyDetailInfo info)
    {
        TrailerList.Children.Clear();
        TrailerErrorText.Visibility = Visibility.Collapsed;
        if (result is null)
        {
            TrailerSection.Visibility = Visibility.Collapsed;
            return;
        }

        TrailerSection.Visibility = Visibility.Visible;
        if (result.Trailers.Count > 0)
        {
            foreach (var trailer in result.Trailers)
            {
                TrailerList.Children.Add(BuildTrailerCard(trailer, info.Title));
            }
            return;
        }

        foreach (var video in result.Youtube.Take(3))
        {
            TrailerList.Children.Add(BuildYoutubeButton(video));
        }
    }

    /// 豆瓣封面卡：16:9 封面 + 一行小字时长；点击实时解析 mp4 直链起播。
    private Border BuildTrailerCard(DoubanTrailerRow trailer, string title)
    {
        var cover = new Border
        {
            Width = 196,
            Height = 110,
            CornerRadius = (CornerRadius)FindResource("TokenRadiusPoster"),
            Background = (Brush)FindResource("SurfaceBrush"),
            ClipToBounds = true,
        };
        var image = new Image { Stretch = Stretch.UniformToFill };
        var grid = new Grid { Children = { image } };
        // Border.CornerRadius 只圆背景、不裁子元素：内容层自己加圆角 Clip，
        // 半径跟 TokenRadiusPoster 一致（12）。
        grid.Clip = new RectangleGeometry(new Rect(0, 0, 196, 110), 12, 12);

        // 播放徽标：居中半透黑圆 + 白色三角，封面圆角走系统 poster 令牌。
        var badge = new Border
        {
            Width = 38,
            Height = 38,
            CornerRadius = new CornerRadius(999),
            Background = new SolidColorBrush(Color.FromArgb(140, 0, 0, 0)),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            Child = new TextBlock
            {
                // Segoe MDL2 的播放 glyph。
                Text = "\uE768",
                FontFamily = (FontFamily)FindResource("IconFont"),
                FontSize = 15,
                Foreground = Brushes.White,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            },
        };
        grid.Children.Add(badge);
        cover.Child = grid;
        _ = LoadCoverAsync(trailer.Cover, image);

        var stack = new StackPanel { Margin = new Thickness(0, 6, 0, 0) };
        if (trailer.Duration.Length > 0)
        {
            // 只放一行时长；区块标题已经是「预告片」，不再重复。
            stack.Children.Add(new TextBlock
            {
                Text = trailer.Duration,
                FontSize = 11.5,
                Foreground = (Brush)FindResource("FaintBrush"),
            });
        }

        var column = new StackPanel { Children = { cover, stack } };
        var button = new Border
        {
            Margin = new Thickness(0, 0, 14, 0),
            Cursor = Cursors.Hand,
            ToolTip = "应用内播放预告片",
            Child = column,
        };
        button.MouseLeftButtonUp += async (_, _) => await PlayTrailerAsync(trailer, title);
        return button;
    }

    /// YouTube 外链回退按钮：跳 https://www.youtube.com/watch?v={key}。
    private Border BuildYoutubeButton(YoutubeVideoRow video)
    {
        var stack = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(14, 8, 14, 8) };
        stack.Children.Add(new TextBlock
        {
            Text = "\uE768",
            FontFamily = (FontFamily)FindResource("IconFont"),
            FontSize = 12,
            Foreground = (Brush)FindResource("MutedBrush"),
            VerticalAlignment = VerticalAlignment.Center,
        });
        stack.Children.Add(new TextBlock
        {
            Text = video.Name.Length == 0 ? "在 YouTube 观看" : video.Name,
            FontSize = 13,
            Foreground = (Brush)FindResource("TextBrush"),
            Margin = new Thickness(8, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
        });
        var capsule = new Border
        {
            CornerRadius = new CornerRadius(999),
            Background = (Brush)FindResource("SurfaceBrush"),
            BorderBrush = new SolidColorBrush(Color.FromArgb(26, 255, 255, 255)),
            BorderThickness = new Thickness(1),
            Margin = new Thickness(0, 0, 10, 0),
            Cursor = Cursors.Hand,
            Child = stack,
        };
        capsule.MouseLeftButtonUp += (_, _) =>
        {
            try
            {
                Process.Start(new ProcessStartInfo
                {
                    FileName = $"https://www.youtube.com/watch?v={video.Key}",
                    UseShellExecute = true,
                });
            }
            catch
            {
                // 浏览器没装 / 协议没注册：静默，按钮本来只是快捷方式。
            }
        };
        return capsule;
    }

    private static async Task LoadCoverAsync(string url, Image target)
    {
        if (url.Length == 0)
        {
            return;
        }
        // 豆瓣封面直连（LoadImageAsync 只对 tmdb 域名走代理）。
        var bitmap = await DailyService.LoadImageAsync(url);
        if (bitmap is not null)
        {
            target.Source = bitmap;
        }
    }

    /// 点击预告片：实时解析豆瓣 mp4 直链（签名临时链接，不缓存）后起播。
    private async Task PlayTrailerAsync(DoubanTrailerRow trailer, string title)
    {
        var error = await TrailerService.ResolveAndPlayAsync(
            Window.GetWindow(this), trailer.TrailerId, title + " 预告片");
        if (error is not null)
        {
            TrailerErrorText.Text = error;
            TrailerErrorText.Visibility = Visibility.Visible;
        }
    }

    /// 详情回来前先用列表条目自带的横版图铺背景，空档期不露灰底。
    private async Task ApplyInitialBackdropAsync(DailyItem item)
    {
        if (string.IsNullOrWhiteSpace(item.BackdropUrl))
        {
            return;
        }
        var bitmap = await DailyService.LoadImageAsync(item.BackdropUrl);
        if (bitmap is null)
        {
            return;
        }
        BackdropBrush.Background = new ImageBrush(bitmap) { Stretch = Stretch.UniformToFill };
        BackdropBlur.Visibility = Visibility.Collapsed;
    }

    // MARK: - 动作

    private void OnBackClick(object sender, RoutedEventArgs e)
    {
        if (NavigationService?.CanGoBack == true)
        {
            NavigationService.GoBack();
        }
    }

    private void OnKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Escape)
        {
            OnBackClick(sender, e);
            e.Handled = true;
        }
    }

    private async void OnSubscribeClick(object sender, RoutedEventArgs e)
    {
        if (_item.Subscribed)
        {
            return;
        }

        SubscribeButton.IsEnabled = false;
        SubscribeButtonText.Text = "正在订阅…";

        var message = await DailyService.SubscribeAsync(_item);
        NoticeText.Text = message;
        NoticeText.Visibility = message.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        UpdateSubscribeState();
    }

    private void UpdateSubscribeState()
    {
        var subscribed = _item.Subscribed;
        SubscribeButton.IsEnabled = !subscribed;
        SubscribeButtonText.Text = subscribed ? "已订阅" : "添加订阅";
        SubscribeGlyph.Text = subscribed ? "\uE73E" : "\uE710";
        SubscribeButton.ToolTip = subscribed
            ? "已经推送到 MoviePilot"
            : "把这个条目推到 MoviePilot 自动搜索下载";
    }

    private string BuildHint()
    {
        var settings = AppServices.Instance.Settings;
        var text = "订阅会把这个条目推到 MoviePilot，由它自动搜索资源并下载。"
                   + "只想先了解的话不用订阅，直接返回列表就行。";

        if (string.IsNullOrWhiteSpace(settings.MoviePilotUrl)
            || string.IsNullOrWhiteSpace(settings.MoviePilotToken))
        {
            text += "\n还没配 MoviePilot：到「设置 → 内容与同步 → 每日推荐」填地址和 API Token "
                    + "后，这里的「添加订阅」才能用。";
        }

        return text;
    }

    private void OnDoubanClick(object sender, RoutedEventArgs e) => OpenUrl(_doubanUrl);

    private void OnTmdbClick(object sender, RoutedEventArgs e) => OpenUrl(_tmdbUrl);

    private void OnImdbClick(object sender, RoutedEventArgs e) => OpenUrl(_imdbUrl);

    private static void OpenUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url))
        {
            return;
        }

        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            System.Diagnostics.Trace.Write("open link failed: " + ex.Message);
        }
    }
}
