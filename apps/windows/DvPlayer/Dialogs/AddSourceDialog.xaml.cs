using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using DvPlayer.Views;

namespace DvPlayer.Dialogs;

/// <summary>
/// 统一「添加」弹框：按「网盘与 NAS / 媒体服务器 / 直播」分组的图标网格。
///
/// 点一个类型就返回它的 id，由调用页进入自己的表单；这里不承载字段。
/// 注册表在 <see cref="SourceKindCatalog"/>，桌面端保持同一份 id、顺序和文案
/// （Android 暂缺 SMB / NFS / WebDAV）。
/// </summary>
public partial class AddSourceDialog : Window
{
    public string? SelectedKind { get; private set; }

    /// <summary>入口允许的分组；null = 全部。</summary>
    private readonly IReadOnlyCollection<SourceKindGroup>? _allowed;

    public AddSourceDialog(IReadOnlyCollection<SourceKindGroup>? allowed = null)
    {
        _allowed = allowed;
        InitializeComponent();
        BuildGroups();
    }

    /// <summary>选一个类型；取消返回 null。allowed 只影响展示，注册表本身不动。</summary>
    public static string? Pick(Window? owner, IReadOnlyCollection<SourceKindGroup>? allowed = null)
    {
        var dialog = new AddSourceDialog(allowed);
        if (owner is not null && !ReferenceEquals(owner, dialog))
        {
            dialog.Owner = owner;
        }
        return dialog.ShowDialog() == true ? dialog.SelectedKind : null;
    }

    private void BuildGroups()
    {
        foreach (var (group, entries) in SourceKindCatalog.Groups(_allowed))
        {
            GroupsHost.Children.Add(new TextBlock
            {
                Text = SourceKindCatalog.GroupTitle(group),
                FontSize = 12,
                FontWeight = FontWeights.SemiBold,
                Foreground = (Brush)FindResource("FaintBrush"),
                Margin = new Thickness(2, 18, 0, 8),
            });

            var wrap = new WrapPanel();
            foreach (var entry in entries)
            {
                wrap.Children.Add(CreateTile(entry));
            }
            GroupsHost.Children.Add(wrap);
        }
    }

    private Button CreateTile(SourceKindEntry entry)
    {
        var button = new Button
        {
            Tag = entry.Id,
            Style = (Style)FindResource("KindTile"),
            ToolTip = "添加 " + entry.Label,
        };

        var content = new StackPanel
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };

        if (entry.Id == "iptv")
        {
            // 直播固定琥珀，和直播页 / 订阅表单同一套。
            content.Children.Add(new Border
            {
                Width = 40,
                Height = 40,
                CornerRadius = new CornerRadius(11),
                Background = new SolidColorBrush(Color.FromArgb(0x26, 0xFF, 0xB0, 0x20)),
                Child = new TextBlock
                {
                    Text = "\uE7F4",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 24,
                    Foreground = new SolidColorBrush(Color.FromRgb(0xFF, 0xB0, 0x20)),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                },
            });
        }
        else
        {
            content.Children.Add(new Image
            {
                Width = 40,
                Height = 40,
                Source = new BitmapImage(new Uri(SourceIcons.Pack(entry.Id), UriKind.Absolute)),
            });
        }

        content.Children.Add(new TextBlock
        {
            Text = entry.Label,
            FontSize = 12.5,
            FontWeight = FontWeights.Medium,
            Foreground = (Brush)FindResource("TextBrush"),
            HorizontalAlignment = HorizontalAlignment.Center,
            Margin = new Thickness(0, 9, 0, 0),
        });

        button.Content = content;
        button.Click += OnKindClick;
        return button;
    }

    /// <summary>重入守卫：翻转动画进行中忽略第二次类型点击，
    /// 防动画重启回跳、也防 SelectedKind 被后点覆盖。</summary>
    private bool _kindClickInFlight;

    private async void OnKindClick(object sender, RoutedEventArgs e)
    {
        if (_kindClickInFlight)
        {
            return;
        }
        if (sender is not Button { Tag: string id })
        {
            return;
        }

        _kindClickInFlight = true;
        SelectedKind = id;
        // 选中后弹框先横向翻走，再由调用页把表单翻转进来。
        if (Content is FrameworkElement root)
        {
            root.RenderTransformOrigin = new Point(0.5, 0.5);
            var scale = new ScaleTransform(1, 1);
            root.RenderTransform = scale;
            scale.BeginAnimation(ScaleTransform.ScaleXProperty,
                new DoubleAnimation(1, 0.02, TimeSpan.FromMilliseconds(150))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseIn },
                });
            await Task.Delay(160);
        }
        // 160ms 等待期间窗口可能已关闭（双击第二条路径、或 ESC / 取消按钮）：
        // 对非 dialog 状态的窗口设 DialogResult 会抛 InvalidOperationException，
        // async void 上无人接住即进程退出，这里用 IsVisible 挡住。
        if (IsVisible)
        {
            DialogResult = true;
        }
    }

    private void OnCancelClick(object sender, RoutedEventArgs e) => DialogResult = false;

    private void OnWindowMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        // 按钮上的点击不能 DragMove，否则会把点击吞掉。
        if (e.OriginalSource is DependencyObject source && InsideButton(source))
        {
            return;
        }

        try
        {
            DragMove();
        }
        catch (InvalidOperationException)
        {
            // 快速点击时鼠标已经抬起，忽略。
        }
    }

    private static bool InsideButton(DependencyObject? node)
    {
        while (node is not null)
        {
            if (node is Button)
            {
                return true;
            }
            node = VisualTreeHelper.GetParent(node);
        }
        return false;
    }
}
