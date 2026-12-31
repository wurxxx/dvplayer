using System.Globalization;
using System.IO;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using DvPlayer.Controls;
using DvPlayer.Services;

namespace DvPlayer.Dialogs;

/// <summary>
/// 自定义源专用导入 / 管理对话框。导入与已有源管理共用同一个深色圆角卡片窗口：
/// 导入走「选择文件或地址 → 识别 → 选站点 / 设置 → 探测 → 添加」；
/// 管理走「设置 / 刷新订阅 / 替换文件 / 删除」。
/// 不提供开发者工具、示例站或第三方源；不把系统 MessageBox 带进深色界面。
/// </summary>
public partial class CustomSourceDialog : Window
{
    private sealed record SettingEditor(
        CustomSettingField Field,
        Func<(bool Ok, JsonElement Value, string? Error)> Read);

    private readonly SourceConfig? _editing;
    private readonly Func<Task<(bool Ok, string? Error)>>? _reconnect;
    private readonly bool _isManage;
    private readonly HashSet<string> _selectedSites = new(StringComparer.Ordinal);
    private readonly HashSet<int> _selectedLives = new();
    private readonly Dictionary<string, (bool Ok, string? Error)> _probeSites = new(StringComparer.Ordinal);
    private readonly Dictionary<int, (bool Ok, string? Error, int? ChannelCount)> _probeLives = new();

    private bool _closed;
    private bool _busy;
    private bool _completed;
    private string? _stagingId;
    private CustomManifest? _manifest;
    private CustomInstanceInfo? _instanceInfo;
    private CustomProbeScript? _probeScript;
    private List<SettingEditor> _importEditors = new();
    private List<SettingEditor> _manageEditors = new();
    private HashSet<string> _manageEnabledSites = new(StringComparer.Ordinal);
    private readonly DispatcherTimer _previewTimer = new() { Interval = TimeSpan.FromMilliseconds(350) };
    private int _previewVersion;
    private int _replacePreviewVersion;
    private const int PrivacyIterations = 100_000;

    /// <summary>导入成功后新建的来源 id（实时直播导入时为空）。</summary>
    public string? ImportedSourceId { get; private set; }

    /// <summary>导入后首次重连是否成功。</summary>
    public bool ImportConnected { get; private set; }

    /// <summary>给调用页显示的结果文案（实时订阅导入 / 删除）。</summary>
    public string? ResultMessage { get; private set; }

    public CustomSourceDialog(
        SourceConfig? editing = null,
        Func<Task<(bool Ok, string? Error)>>? reconnect = null)
    {
        _editing = editing;
        _isManage = editing is not null;
        _reconnect = reconnect;
        InitializeComponent();
        _previewTimer.Tick += async (_, _) =>
        {
            _previewTimer.Stop();
            await PreviewCurrentAsync();
        };
        Closed += (_, _) => _closed = true;
        Loaded += OnDialogLoaded;

        if (_isManage)
        {
            TitleText.Text = "管理自定义源";
            FooterCloseButton.Content = "关闭";
            ConfirmButton.Visibility = Visibility.Collapsed;
            ImportPanel.Visibility = Visibility.Collapsed;
            ImportManifestPanel.Visibility = Visibility.Collapsed;
            ManagePanel.Visibility = Visibility.Visible;
            ManageSaveButton.Visibility = Visibility.Visible;
            ManageNameBox.TextChanged += (_, _) => UpdateManageControls();
            ManageProxyBox.TextChanged += (_, _) => UpdateManageControls();
        }
        else
        {
            TitleText.Text = "添加自定义源";
            FooterCloseButton.Content = "取消";
            ConfirmButton.Visibility = Visibility.Collapsed;
            ImportPanel.Visibility = Visibility.Visible;
            ImportManifestPanel.Visibility = Visibility.Collapsed;
            ManagePanel.Visibility = Visibility.Collapsed;
        }
    }

    private async void OnDialogLoaded(object sender, RoutedEventArgs e)
    {
        var area = SystemParameters.WorkArea;
        if (area.Width > 320 && area.Height > 240)
        {
            Width = Math.Min(640, Math.Max(520, area.Width - 48));
            Height = Math.Min(_isManage ? 560 : 460, Math.Max(420, area.Height - 48));
        }

        OnImportModeChanged(this, new RoutedEventArgs());
        if (_isManage)
        {
            await LoadManageAsync();
        }
    }

    // —— 状态 / 通用 ——

    private void SetStatus(string text, bool error = false)
    {
        StatusText.Text = text ?? string.Empty;
        StatusText.Visibility = string.IsNullOrWhiteSpace(StatusText.Text) ? Visibility.Collapsed : Visibility.Visible;
        StatusText.SetResourceReference(TextBlock.ForegroundProperty, error ? "DangerBrush" : "FaintBrush");
    }

    private void SetBusy(bool busy)
    {
        _busy = busy;
        if (BodyScroll is not null)
        {
            BodyScroll.IsEnabled = !busy;
        }

        UpdateImportControlStates();
        UpdateManageControls();
    }

    private void OnCloseClick(object sender, RoutedEventArgs e) => Close();

    private void OnWindowPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Escape)
        {
            e.Handled = true;
            Close();
        }
    }

    private void OnWindowMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        // 可交互控件和滚动条不拖窗口，否则一键点击会被 DragMove 吞掉。
        if (e.OriginalSource is DependencyObject source && InsideInteractive(source))
        {
            return;
        }

        try
        {
            DragMove();
        }
        catch (InvalidOperationException)
        {
            // 快速点击时鼠标可能已经抬起，忽略。
        }
    }

    private static bool InsideInteractive(DependencyObject node)
    {
        for (DependencyObject? current = node; current is not null; current = VisualTreeHelper.GetParent(current))
        {
            if (current is ButtonBase or TextBoxBase or ToggleButton or ComboBox or ComboBoxItem
                or ScrollBar or Thumb or Slider or SecretBox)
            {
                return true;
            }
        }

        return false;
    }

    // —— 拖入文件 ——

    private void OnWindowDragOver(object sender, DragEventArgs e)
    {
        e.Effects = e.Data.GetDataPresent(DataFormats.FileDrop)
            ? DragDropEffects.Copy
            : DragDropEffects.None;
        e.Handled = true;
    }

    private void OnWindowDrop(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(DataFormats.FileDrop) is not string[] { Length: > 0 } files)
        {
            return;
        }

        var file = files[0];
        if (string.IsNullOrWhiteSpace(file) || !File.Exists(file))
        {
            return;
        }

        e.Handled = true;
        if (_isManage)
        {
            SetReplaceFilePath(file);
        }
        else
        {
            LocalSourceRadio.IsChecked = true;
            OnImportModeChanged(this, new RoutedEventArgs());
            LocalPathBox.Text = file;
            SchedulePreview();
        }
    }

    // —— 导入：输入 ——

    private void OnImportModeChanged(object sender, RoutedEventArgs e)
    {
        if (LocalImportPanel is null || UrlImportPanel is null || LocalSourceRadio is null)
        {
            return;
        }

        var local = LocalSourceRadio.IsChecked == true;
        LocalImportPanel.Visibility = local ? Visibility.Visible : Visibility.Collapsed;
        UrlImportPanel.Visibility = local ? Visibility.Collapsed : Visibility.Visible;
        if (!_isManage && !_busy)
        {
            _previewTimer.Stop();
            ++_previewVersion;
            ClearImportPreview();
            SchedulePreview();
        }
    }

    private static string InitialCustomSourceDirectory()
    {
        var last = AppServices.Instance.Settings.LastCustomSourceFolder;
        if (!string.IsNullOrWhiteSpace(last) && Directory.Exists(last))
        {
            return last;
        }

        var dir = CustomSourceClient.DataDir;
        return Directory.Exists(dir) ? dir : Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments);
    }

    private static void RememberCustomSourceFolder(string filePath)
    {
        var folder = Path.GetDirectoryName(filePath);
        if (string.IsNullOrWhiteSpace(folder) || !Directory.Exists(folder))
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        if (string.Equals(settings.LastCustomSourceFolder, folder, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        settings.LastCustomSourceFolder = folder;
        settings.Save();
    }

    private void OnLocalBrowseClick(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFileDialog
        {
            Title = "选择自定义源文件",
            InitialDirectory = InitialCustomSourceDirectory(),
            Filter = "自定义源文件|*.js;*.json;*.enc;*.m3u;*.m3u8;*.txt|所有文件|*.*",
            CheckFileExists = true,
        };
        if (dialog.ShowDialog(this) == true)
        {
            RememberCustomSourceFolder(dialog.FileName);
            LocalSourceRadio.IsChecked = true;
            OnImportModeChanged(this, new RoutedEventArgs());
            LocalPathBox.Text = dialog.FileName;
            SchedulePreview();
        }
    }

    private bool ConfirmAllowHttp(string message)
    {
        var confirmed = ConfirmDialog.Ask(
            this,
            "允许明文 HTTP",
            message,
            "允许",
            danger: true);
        if (confirmed)
        {
            AllowHttpCheck.IsChecked = true;
        }

        return confirmed;
    }

    private async void OnPreviewClick(object sender, RoutedEventArgs e)
    {
        await PreviewCurrentAsync();
    }

    private void OnImportInputChanged(object sender, TextChangedEventArgs e)
    {
        if (_isManage || _completed) return;
        _previewTimer.Stop();
        ++_previewVersion;
        ClearImportPreview();
        if (_busy) return;
        SetStatus(string.Empty);
        SchedulePreview();
    }

    private void SchedulePreview()
    {
        if (_isManage || _busy || _completed) return;
        var local = LocalSourceRadio.IsChecked == true;
        var value = (local ? LocalPathBox.Text : UrlBox.Text).Trim();
        if (value.Length == 0) return;
        _previewTimer.Stop();
        _previewTimer.Start();
    }

    private async Task PreviewCurrentAsync()
    {
        if (_busy || _isManage || _completed) return;
        var local = LocalSourceRadio.IsChecked == true;
        var path = LocalPathBox.Text.Trim();
        var url = UrlBox.Text.Trim();
        if (local)
        {
            if (path.Length == 0)
            {
                SetStatus(string.Empty);
                return;
            }
            if (!File.Exists(path))
            {
                ClearImportPreview();
                SetStatus("文件不存在。", true);
                UpdateImportControlStates();
                return;
            }
        }
        else
        {
            if (url.Length == 0)
            {
                SetStatus(string.Empty);
                return;
            }
            if (!Uri.TryCreate(url, UriKind.Absolute, out var parsed) ||
                parsed.Scheme is not ("http" or "https"))
            {
                ClearImportPreview();
                SetStatus("请输入有效的订阅地址。", true);
                UpdateImportControlStates();
                return;
            }
            if (parsed.Scheme == "http" && AllowHttpCheck.IsChecked != true &&
                !ConfirmAllowHttp("该地址使用明文 HTTP，需先确认允许才能读取。"))
            {
                ClearImportPreview();
                SetStatus("未允许明文 HTTP。", true);
                UpdateImportControlStates();
                return;
            }
        }

        var version = ++_previewVersion;
        ClearImportPreview();
        await RunPreviewAsync(local, path, url, "", null,
            AllowHttpCheck.IsChecked == true, version);
    }

    private async Task RunPreviewAsync(
        bool local, string path, string url, string userAgent, string? key, bool allowHttp, int version)
    {
        SetBusy(true);
        SetStatus(string.Empty);
        var result = local
            ? await CustomSourceClient.PreviewFileAsync(
                CustomSourceClient.DataDir, path, key, allowHttp, userAgent)
            : await CustomSourceClient.PreviewUrlAsync(
                CustomSourceClient.DataDir, url, userAgent, allowHttp, key);
        if (_closed)
        {
            return;
        }
        if (version != _previewVersion)
        {
            SetBusy(false);
            return;
        }

        SetBusy(false);
        if (!result.Ok)
        {
            ClearImportPreview();
            if (result.IsHttpConfirmError)
            {
                if (ConfirmAllowHttp("该来源使用明文 HTTP，需确认允许后重试。"))
                {
                    await RunPreviewAsync(local, path, url, userAgent, null,
                        AllowHttpCheck.IsChecked == true, version);
                }
                else
                {
                    SetStatus("未允许明文 HTTP。", true);
                }

                return;
            }

            SetStatus(result.IsKeyError
                ? "无法读取该文件。"
                : result.IsInteractionRequired ? "该来源需要原站验证。" : "不支持该文件或无法识别。", true);
            return;
        }

        ApplyImportPreview(result.Data!);
    }

    private void ClearImportPreview()
    {
        _manifest = null;
        _stagingId = null;
        _selectedSites.Clear();
        _selectedLives.Clear();
        _probeSites.Clear();
        _probeLives.Clear();
        _probeScript = null;
        _importEditors = new List<SettingEditor>();
        ImportInfoHost.Children.Clear();
        ImportSettingsHost.Children.Clear();
        SitesHost.Children.Clear();
        LivesHost.Children.Clear();
        WarehouseHost.Children.Clear();
        ImportManifestPanel.Visibility = Visibility.Collapsed;
        ImportDetailsPanel.Visibility = Visibility.Collapsed;
        ProbePanel.Visibility = Visibility.Collapsed;
        ProbeStatusText.Text = string.Empty;
        TvBoxPanel.Visibility = Visibility.Collapsed;
        PlaylistPanel.Visibility = Visibility.Collapsed;
        ImportSettingsPanel.Visibility = Visibility.Collapsed;
        DisplayNameBox.Text = string.Empty;
        ConfirmButton.Visibility = Visibility.Collapsed;
    }

    private void ApplyImportPreview(CustomManifest preview)
    {
        _manifest = preview;
        _stagingId = preview.IsEncryptedPlaceholder ? null : preview.StagingId;
        _selectedSites.Clear();
        _selectedLives.Clear();
        _probeSites.Clear();
        _probeLives.Clear();
        _probeScript = null;
        _importEditors = new List<SettingEditor>();

        ImportManifestPanel.Visibility = Visibility.Visible;
        ImportInfoHost.Visibility = Visibility.Collapsed;
        ImportSettingsPanel.Visibility = Visibility.Collapsed;
        TvBoxPanel.Visibility = Visibility.Collapsed;
        PlaylistPanel.Visibility = Visibility.Collapsed;
        ProbePanel.Visibility = Visibility.Collapsed;
        ProbeStatusText.Text = string.Empty;
        if (preview.IsEncryptedPlaceholder)
        {
            ImportDetailsPanel.Visibility = Visibility.Collapsed;
            ConfirmButton.Visibility = Visibility.Collapsed;
            SetStatus("无法打开该文件。", true);
            UpdateImportControlStates();
            return;
        }

        ImportDetailsPanel.Visibility = Visibility.Visible;
        DisplayNameBox.Text = preview.DisplayName;
        if (preview.TvBox is not null)
        {
            // TVBox 的站点/直播选择 UI 已移除；保留核心支持时默认选择全部可用站点。
            foreach (var site in preview.TvBox.Sites.Where(site => site.Status == "supported" && site.Key.Length > 0))
            {
                _selectedSites.Add(site.Key);
            }
        }

        if (preview.Permissions.Http && AllowHttpCheck.IsChecked != true)
        {
            var confirmed = ConfirmDialog.Ask(
                this,
                "允许明文 HTTP",
                "该来源使用明文 HTTP，确认允许？",
                "允许",
                danger: true);
            AllowHttpCheck.IsChecked = confirmed;
            SetStatus(confirmed ? string.Empty : "未允许明文 HTTP。", !confirmed);
        }
        else
        {
            SetStatus(string.Empty);
        }

        if (!preview.CanConfirm)
        {
            SetStatus("当前内容不支持直接导入。", true);
        }

        UpdateImportControlStates();
    }

    private static string FormatLabel(string format) => format switch
    {
        "dvplayer" => "DVPlayer",
        "tvbox" => "TVBox",
        "playlist" => "直播清单",
        "" => "未识别",
        _ => format,
    };

    private static string FormatBytes(long bytes) => bytes switch
    {
        >= 1024 * 1024 => $"{bytes / 1024.0 / 1024.0:0.##} MB",
        >= 1024 => $"{bytes / 1024.0:0.##} KB",
        _ => $"{bytes} B",
    };

    private static void AddInfoRow(StackPanel host, string label, string value)
    {
        var row = new Grid { Margin = new Thickness(0, 3, 0, 3) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(96) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var caption = new TextBlock
        {
            Text = label,
            FontSize = 12.5,
            VerticalAlignment = VerticalAlignment.Top,
        };
        caption.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");

        var content = new TextBlock
        {
            Text = value,
            FontSize = 12.5,
            TextWrapping = TextWrapping.Wrap,
            VerticalAlignment = VerticalAlignment.Top,
            ToolTip = value,
        };
        content.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
        Grid.SetColumn(content, 1);

        row.Children.Add(caption);
        row.Children.Add(content);
        host.Children.Add(row);
    }

    private static void FillSummary(StackPanel host, CustomManifest manifest, bool includeName = true)
    {
        if (manifest.IsEncryptedPlaceholder)
        {
            AddInfoRow(host, "格式", "源文件");
            AddInfoRow(host, "状态", "无法读取源文件");
            if (manifest.Size is long size)
            {
                AddInfoRow(host, "大小", FormatBytes(size));
            }

            return;
        }

        if (includeName && manifest.DisplayName.Length > 0)
        {
            AddInfoRow(host, "名称", manifest.DisplayName);
        }

        AddInfoRow(host, "格式", FormatLabel(manifest.Format));
        if (manifest.Version.Length > 0)
        {
            AddInfoRow(host, "版本", manifest.Version.StartsWith('v') ? manifest.Version : "v" + manifest.Version);
        }

        if (manifest.Permissions.Http)
        {
            AddInfoRow(host, "HTTP", manifest.AllowHttpDeclared ? "已声明" : "需确认");
        }

        if (manifest.Duplicates.Count > 0)
        {
            AddInfoRow(host, "重复",
                string.Join("；", manifest.Duplicates.Select(item =>
                    string.IsNullOrWhiteSpace(item.DisplayName) ? item.AssetId : item.DisplayName)));
        }
    }

    // —— 设置表单 ——

    private static string FieldDisplayName(CustomSettingField field) =>
        string.IsNullOrWhiteSpace(field.Label) ? field.Key : field.Label;

    private static string DefaultText(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.String => value.GetString() ?? string.Empty,
        JsonValueKind.Number => value.GetRawText(),
        JsonValueKind.True => "true",
        JsonValueKind.False => "false",
        _ => string.Empty,
    };

    private static bool SameJson(JsonElement left, JsonElement right)
    {
        if (left.ValueKind == JsonValueKind.Number && right.ValueKind == JsonValueKind.Number &&
            left.TryGetDouble(out var l) && right.TryGetDouble(out var r))
        {
            return Math.Abs(l - r) < 1e-9;
        }

        if (left.ValueKind == right.ValueKind)
        {
            return left.GetRawText() == right.GetRawText();
        }

        return left.ToString() == right.ToString();
    }

    private List<SettingEditor> BuildSettingsForm(
        IReadOnlyList<CustomSettingField> fields, StackPanel host,
        IReadOnlyDictionary<string, JsonElement>? current = null)
    {
        host.Children.Clear();
        var editors = new List<SettingEditor>();
        foreach (var field in fields)
        {
            var initial = current is not null && current.TryGetValue(field.Key, out var saved)
                ? saved
                : field.Default;
            var label = new TextBlock
            {
                Text = FieldDisplayName(field),
                FontSize = 12.5,
                Margin = new Thickness(0, 10, 0, 5),
            };
            label.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            host.Children.Add(label);

            switch (field.Kind)
            {
                case "bool":
                {
                    var check = new CheckBox
                    {
                        Content = "开启",
                        IsChecked = initial.ValueKind == JsonValueKind.True,
                        Margin = new Thickness(0, 2, 0, 2),
                    };
                    host.Children.Add(check);
                    editors.Add(new SettingEditor(field, () =>
                        (true, JsonSerializer.SerializeToElement(check.IsChecked == true), null)));
                    break;
                }
                case "select":
                {
                    var combo = new ComboBox
                    {
                        Style = (Style)FindResource("Select"),
                        Height = 34,
                        HorizontalAlignment = HorizontalAlignment.Stretch,
                    };
                    foreach (var option in field.Options)
                    {
                        var item = new ComboBoxItem
                        {
                            Content = string.IsNullOrWhiteSpace(option.Label)
                                ? DefaultText(option.Value)
                                : option.Label,
                            Tag = option.Value.Clone(),
                        };
                        combo.Items.Add(item);
                        if (SameJson(option.Value, initial))
                        {
                            combo.SelectedItem = item;
                        }
                    }

                    if (combo.SelectedItem is null && combo.Items.Count > 0)
                    {
                        combo.SelectedIndex = 0;
                    }

                    host.Children.Add(combo);
                    editors.Add(new SettingEditor(field, () =>
                    {
                        if (combo.SelectedItem is ComboBoxItem { Tag: JsonElement selected })
                        {
                            return (true, selected.Clone(), null);
                        }

                        return (false, default, "请选择「" + FieldDisplayName(field) + "」");
                    }));
                    break;
                }
                case "number":
                {
                    var box = new TextBox
                    {
                        Style = (Style)FindResource("InputForm"),
                        Text = DefaultText(initial),
                    };
                    InputHint.SetText(box, "数字");
                    host.Children.Add(box);
                    editors.Add(new SettingEditor(field, () =>
                    {
                        var text = box.Text.Trim();
                        if (text.Length == 0)
                        {
                            if (field.Default.ValueKind == JsonValueKind.Number)
                            {
                                return (true, field.Default.Clone(), null);
                            }

                            var fallback = DefaultText(field.Default);
                            if (double.TryParse(fallback, NumberStyles.Float,
                                    CultureInfo.InvariantCulture, out var defaultNumber))
                            {
                                return (true, JsonSerializer.SerializeToElement(defaultNumber), null);
                            }

                            if (!field.Required)
                            {
                                return (true, JsonSerializer.SerializeToElement(0d), null);
                            }

                            return (false, default, "「" + FieldDisplayName(field) + "」需要数字");
                        }

                        if (!double.TryParse(text, NumberStyles.Float,
                                CultureInfo.InvariantCulture, out var number))
                        {
                            return (false, default, "「" + FieldDisplayName(field) + "」需要数字");
                        }

                        return (true, JsonSerializer.SerializeToElement(number), null);
                    }));
                    break;
                }
                default:
                {
                    var box = new TextBox
                    {
                        Style = (Style)FindResource("InputForm"),
                        Text = DefaultText(initial),
                    };
                    InputHint.SetText(box, field.Kind == "url" ? "https://…" : "输入内容");
                    host.Children.Add(box);
                    editors.Add(new SettingEditor(field, () =>
                        (true, JsonSerializer.SerializeToElement(box.Text), null)));
                    break;
                }
            }

        }

        return editors;
    }

    private void BuildImportSettings(CustomManifest manifest)
    {
        var hasFields = manifest.SettingsFields.Count > 0;
        ImportSettingsPanel.Visibility = hasFields ? Visibility.Visible : Visibility.Collapsed;
        _importEditors = hasFields
            ? BuildSettingsForm(manifest.SettingsFields, ImportSettingsHost)
            : new List<SettingEditor>();
        if (!hasFields)
        {
            ImportSettingsHost.Children.Clear();
        }
    }

    private static (bool Ok, Dictionary<string, JsonElement> Settings, string? Error) CollectSettings(
        IReadOnlyList<SettingEditor> editors)
    {
        var settings = new Dictionary<string, JsonElement>(StringComparer.Ordinal);
        foreach (var editor in editors)
        {
            var (ok, value, error) = editor.Read();
            if (!ok)
            {
                return (false, settings, error ?? "设置项无效");
            }

            settings[editor.Field.Key] = value;
        }

        return (true, settings, null);
    }

    // —— 导入：TVBox / 直播清单 ——

    private void RenderTvBox(CustomManifest preview)
    {
        var tv = preview.TvBox;
        if (tv is null)
        {
            TvBoxPanel.Visibility = Visibility.Collapsed;
            WarehouseHost.Children.Clear();
            SitesHost.Children.Clear();
            LivesHost.Children.Clear();
            return;
        }

        TvBoxPanel.Visibility = Visibility.Visible;
        TvBoxCountsText.Text =
            $"站点 {tv.Counts.Sites} · 可用 {tv.Counts.SupportedSites} · 不支持 {tv.Counts.UnsupportedSites}" +
            $" · 直播 {tv.Counts.Lives} · 解析 {tv.Counts.Parses}";
        var spiderText = tv.SpiderPresent
            ? (tv.SpiderDeclaredMd5 ? "spider · 已声明 MD5 · 不执行" : "spider · 不执行")
            : string.Empty;
        TvBoxSpiderText.Text = spiderText;
        TvBoxSpiderText.Visibility = spiderText.Length > 0 ? Visibility.Visible : Visibility.Collapsed;

        WarehouseHost.Children.Clear();
        if (tv.Warehouses.Count > 0)
        {
            WarehousePanel.Visibility = Visibility.Visible;
            WarehouseHintText.Text = preview.RequiresWarehouseSelection
                ? "选择要加载的仓库"
                : $"仓库 {tv.Warehouses.Count} 个";
            foreach (var warehouse in tv.Warehouses)
            {
                var row = new Grid { Margin = new Thickness(0, 2, 0, 2) };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
                var name = new TextBlock
                {
                    Text = string.IsNullOrWhiteSpace(warehouse.Name) ? $"仓库 {warehouse.Index + 1}" : warehouse.Name,
                    FontSize = 12.5,
                    TextTrimming = TextTrimming.CharacterEllipsis,
                };
                name.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
                info.Children.Add(name);
                if (!string.IsNullOrWhiteSpace(warehouse.Host))
                {
                    var host = new TextBlock
                    {
                        Text = warehouse.Host,
                        FontSize = 11.5,
                        TextTrimming = TextTrimming.CharacterEllipsis,
                    };
                    host.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
                    info.Children.Add(host);
                }

                var pick = new Button
                {
                    Content = "选择此仓库",
                    Style = (Style)FindResource("GhostButtonCompact"),
                    Tag = warehouse.Index,
                    Margin = new Thickness(10, 0, 0, 0),
                    VerticalAlignment = VerticalAlignment.Center,
                };
                pick.Click += OnWarehouseClick;
                Grid.SetColumn(pick, 1);
                row.Children.Add(info);
                row.Children.Add(pick);
                WarehouseHost.Children.Add(row);
            }
        }
        else
        {
            WarehousePanel.Visibility = Visibility.Collapsed;
        }

        SitesSection.Visibility = tv.Sites.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        SitesHintText.Text = tv.Counts.SupportedSites > 0
            ? $"可选 {tv.Counts.SupportedSites} · 不支持 {tv.Counts.UnsupportedSites}"
            : "无可直接运行站点";
        BuildSites(tv);

        LivesSection.Visibility = tv.Lives.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        BuildLives(tv);
    }

    private bool ProbeSiteFor(string key, out bool ok, out string? error)
    {
        if (_probeSites.TryGetValue(key, out var probe))
        {
            ok = probe.Ok;
            error = probe.Error;
            return true;
        }

        ok = false;
        error = null;
        return false;
    }

    private void BuildSites(CustomTvBox tv)
    {
        SitesHost.Children.Clear();
        foreach (var site in tv.Sites)
        {
            var supported = site.Status == "supported";
            var content = new StackPanel();
            var title = new TextBlock
            {
                Text = site.Name + (site.Key.Length > 0 ? "  ·  " + site.Key : string.Empty),
                FontSize = 12.5,
                TextTrimming = TextTrimming.CharacterEllipsis,
            };
            title.SetResourceReference(TextBlock.ForegroundProperty, supported ? "TextBrush" : "MutedBrush");
            content.Children.Add(title);

            var metaParts = new List<string> { $"类型 {site.Type}" };
            if (!string.IsNullOrEmpty(site.ExtKind) && site.ExtKind != "none") metaParts.Add("ext:" + site.ExtKind);
            if (site.Searchable) metaParts.Add("可搜索");
            if (site.QuickSearch) metaParts.Add("快捷搜索");
            if (site.Filterable) metaParts.Add("可筛选");
            if (site.Http) metaParts.Add("明文 HTTP");
            var meta = new TextBlock
            {
                Text = string.Join(" · ", metaParts),
                FontSize = 11.5,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 2, 0, 0),
            };
            meta.SetResourceReference(TextBlock.ForegroundProperty, site.Http ? "DangerBrush" : "FaintBrush");
            content.Children.Add(meta);

            var detailText = supported
                ? (site.Api.Length > 0 ? site.Api : string.Empty)
                : (site.Reason.Length > 0 ? "不支持：" + site.Reason : "不支持");
            if (detailText.Length > 0)
            {
                var detail = new TextBlock
                {
                    Text = detailText,
                    FontSize = 11.5,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 2, 0, 0),
                };
                detail.SetResourceReference(TextBlock.ForegroundProperty,
                    supported ? "FaintBrush" : "DangerBrush");
                content.Children.Add(detail);
            }

            if (ProbeSiteFor(site.Key, out var ok, out var error))
            {
                var probeBlock = new TextBlock
                {
                    Text = ok ? "探测通过" : "探测失败：" + (error ?? "未知错误"),
                    FontSize = 11.5,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 2, 0, 0),
                };
                probeBlock.SetResourceReference(TextBlock.ForegroundProperty, ok ? "SuccessBrush" : "DangerBrush");
                content.Children.Add(probeBlock);
            }

            var check = new CheckBox
            {
                Content = content,
                IsEnabled = supported,
                IsChecked = supported && _selectedSites.Contains(site.Key),
                Margin = new Thickness(0, 2, 0, 2),
            };
            if (supported)
            {
                var key = site.Key;
                check.Checked += (_, _) =>
                {
                    _selectedSites.Add(key);
                    UpdateImportControlStates();
                };
                check.Unchecked += (_, _) =>
                {
                    _selectedSites.Remove(key);
                    UpdateImportControlStates();
                };
            }

            SitesHost.Children.Add(check);
        }
    }

    private void BuildLives(CustomTvBox tv)
    {
        LivesHost.Children.Clear();
        foreach (var live in tv.Lives)
        {
            var supported = live.Status == "validate";
            var content = new StackPanel();
            var title = new TextBlock
            {
                Text = live.Name.Length > 0 ? live.Name : $"直播源 {live.Index + 1}",
                FontSize = 12.5,
                TextTrimming = TextTrimming.CharacterEllipsis,
            };
            title.SetResourceReference(TextBlock.ForegroundProperty, supported ? "TextBrush" : "MutedBrush");
            content.Children.Add(title);

            var metaParts = new List<string> { $"类型 {live.Type}" };
            if (live.UrlHost.Length > 0) metaParts.Add(live.UrlHost);
            if (live.HasUa) metaParts.Add("带 UA");
            if (live.Http) metaParts.Add("明文 HTTP");
            var meta = new TextBlock
            {
                Text = string.Join(" · ", metaParts),
                FontSize = 11.5,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 2, 0, 0),
            };
            meta.SetResourceReference(TextBlock.ForegroundProperty, live.Http ? "DangerBrush" : "FaintBrush");
            content.Children.Add(meta);

            if (!supported && live.Reason.Length > 0)
            {
                var reason = new TextBlock
                {
                    Text = "不支持：" + live.Reason,
                    FontSize = 11.5,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 2, 0, 0),
                };
                reason.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
                content.Children.Add(reason);
            }

            if (_probeLives.TryGetValue(live.Index, out var probe))
            {
                var probeText = probe.Ok
                    ? (probe.ChannelCount is int count
                        ? $"探测通过 · {count} 个频道"
                        : "探测通过")
                    : "探测失败：" + (probe.Error ?? "未知错误");
                var probeBlock = new TextBlock
                {
                    Text = probeText,
                    FontSize = 11.5,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 2, 0, 0),
                };
                probeBlock.SetResourceReference(TextBlock.ForegroundProperty,
                    probe.Ok ? "SuccessBrush" : "DangerBrush");
                content.Children.Add(probeBlock);
            }

            var check = new CheckBox
            {
                Content = content,
                IsEnabled = supported,
                IsChecked = supported && _selectedLives.Contains(live.Index),
                Margin = new Thickness(0, 2, 0, 2),
            };
            if (supported)
            {
                var index = live.Index;
                check.Checked += (_, _) =>
                {
                    _selectedLives.Add(index);
                    UpdateImportControlStates();
                };
                check.Unchecked += (_, _) =>
                {
                    _selectedLives.Remove(index);
                    UpdateImportControlStates();
                };
            }

            LivesHost.Children.Add(check);
        }
    }

    private void RenderPlaylist(CustomManifest preview)
    {
        var playlist = preview.Playlist;
        PlaylistPanel.Visibility = playlist is null ? Visibility.Collapsed : Visibility.Visible;
        if (playlist is null)
        {
            return;
        }

        var text = $"频道 {playlist.ChannelCount} 个";
        if (playlist.Groups.Count > 0)
        {
            var groups = playlist.Groups.Take(8).ToList();
            text += " · 分组：" + string.Join("、", groups) +
                    (playlist.Groups.Count > groups.Count ? " …" : string.Empty);
        }

        text += playlist.LocalFileOnly
            ? "\n本地直播清单请通过 IPTV 页面添加文件；本入口只导入在线直播订阅。"
            : "\n确认后会校验清单并作为直播订阅加入直播页，不会创建点播源。";
        PlaylistInfoText.Text = text;
    }

    private void OnSelectAllSitesClick(object sender, RoutedEventArgs e)
    {
        if (_manifest?.TvBox is not { } tv)
        {
            return;
        }

        _selectedSites.Clear();
        foreach (var site in tv.Sites.Where(item => item.Status == "supported"))
        {
            _selectedSites.Add(site.Key);
        }

        BuildSites(tv);
        UpdateImportControlStates();
    }

    private void OnClearSelectionClick(object sender, RoutedEventArgs e)
    {
        _selectedSites.Clear();
        _selectedLives.Clear();
        _probeSites.Clear();
        _probeLives.Clear();
        ProbeStatusText.Text = string.Empty;
        if (_manifest?.TvBox is { } tv)
        {
            BuildSites(tv);
            BuildLives(tv);
        }

        UpdateImportControlStates();
    }

    private bool SelectionIsValid =>
        _manifest?.TvBox is null || _selectedSites.Count > 0 || _selectedLives.Count > 0;

    private bool ImportHttpAllowed =>
        _manifest is null || !_manifest.Permissions.Http || AllowHttpCheck.IsChecked == true;

    private void UpdateImportControlStates()
    {
        if (_isManage || ConfirmButton is null || ProbeButton is null)
        {
            return;
        }

        PreviewButton.IsEnabled = !_busy && !_completed;
        if (_completed)
        {
            ConfirmButton.Visibility = Visibility.Visible;
            ConfirmButton.IsEnabled = true;
            ConfirmButton.Content = "完成";
            ProbeButton.IsEnabled = false;
            return;
        }

        var previewReady = _manifest is { IsEncryptedPlaceholder: false } && !string.IsNullOrEmpty(_stagingId);
        ProbeButton.IsEnabled = !_busy && previewReady && ImportHttpAllowed && SelectionIsValid;
        ConfirmButton.Visibility = previewReady ? Visibility.Visible : Visibility.Collapsed;
        ConfirmButton.IsEnabled = !_busy && previewReady && _manifest!.CanConfirm &&
                                  ImportHttpAllowed && SelectionIsValid;
        ConfirmButton.Content = _manifest?.Format == "playlist" ? "导入直播订阅" : "添加";
    }

    private async void OnWarehouseClick(object sender, RoutedEventArgs e)
    {
        if (_busy || sender is not Button { Tag: int index } || _manifest is null ||
            string.IsNullOrEmpty(_stagingId))
        {
            return;
        }

        var allowHttp = AllowHttpCheck.IsChecked == true;
        SetBusy(true);
        SetStatus($"正在加载仓库 {index + 1}…");
        var result = await CustomSourceClient.SelectWarehouseAsync(
            CustomSourceClient.DataDir, _stagingId, index, allowHttp, null);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!result.Ok)
        {
            if (result.IsHttpConfirmError && ConfirmAllowHttp("所选仓库使用明文 HTTP，需确认允许后加载。"))
            {
                OnWarehouseClick(sender, e);
                return;
            }

            if (result.IsKeyError)
            {
                SetStatus("无法加载仓库：" + result.ErrorMessage, true);
                return;
            }

            SetStatus("加载仓库失败：" + result.ErrorMessage, true);
            return;
        }

        ApplyImportPreview(result.Data!);
        SetStatus($"已加载仓库 {index + 1}；请选择要启用的站点或直播源。");
    }

    private async void OnProbeClick(object sender, RoutedEventArgs e)
    {
        if (_busy || _isManage || _manifest is null || string.IsNullOrEmpty(_stagingId))
        {
            return;
        }

        if (_manifest.TvBox is not null && !SelectionIsValid)
        {
            SetStatus("请至少选择一个可用站点或直播源后再探测。", true);
            return;
        }

        if (!ImportHttpAllowed)
        {
            SetStatus("请先勾选“允许明文 HTTP”。", true);
            return;
        }

        var allowHttp = AllowHttpCheck.IsChecked == true;
        SetBusy(true);
        SetStatus("正在探测所选内容…");
        ProbeStatusText.Text = "正在探测…";
        var result = await CustomSourceClient.ProbeAsync(
            CustomSourceClient.DataDir, _stagingId, _selectedSites.ToList(), _selectedLives.ToList(),
            allowHttp, null);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!result.Ok)
        {
            ProbeStatusText.Text = string.Empty;
            if (result.IsKeyError)
            {
                SetStatus("无法探测该来源：" + result.ErrorMessage, true);
                return;
            }

            SetStatus((result.IsInteractionRequired ? "探测需要原站交互或验证：" : "探测失败：") + result.ErrorMessage, true);
            return;
        }

        var probe = result.Data!;
        _probeSites.Clear();
        foreach (var site in probe.Sites)
        {
            if (!string.IsNullOrEmpty(site.Key))
            {
                _probeSites[site.Key] = (site.Ok, site.Error);
            }
        }

        _probeLives.Clear();
        foreach (var live in probe.Lives)
        {
            _probeLives[live.Index] = (live.Ok, live.Error, live.ChannelCount);
        }

        _probeScript = probe.Script;
        if (_manifest.TvBox is { } tv)
        {
            BuildSites(tv);
            BuildLives(tv);
        }

        string summary;
        if (_probeScript is { } script)
        {
            summary = script.Ok
                ? (script.ChannelCount is int count ? $"探测通过 · {count} 个频道" : "探测通过")
                : "探测失败：" + (script.Error ?? "未知错误");
        }
        else if (probe.Sites.Count > 0 || probe.Lives.Count > 0)
        {
            var okSites = probe.Sites.Count(item => item.Ok);
            var okLives = probe.Lives.Count(item => item.Ok);
            summary = $"站点通过 {okSites}/{probe.Sites.Count}，直播通过 {okLives}/{probe.Lives.Count}";
        }
        else
        {
            summary = "探测完成";
        }

        ProbeStatusText.Text = summary;
        SetStatus(summary + "。", summary.StartsWith("探测失败", StringComparison.Ordinal));
    }

    // —— 导入：确认 ——

    private async void OnConfirmClick(object sender, RoutedEventArgs e)
    {
        if (_busy)
        {
            return;
        }

        if (_completed)
        {
            DialogResult = true;
            return;
        }

        if (_isManage || _manifest is null || string.IsNullOrEmpty(_stagingId))
        {
            SetStatus("请先预览来源内容。", true);
            return;
        }

        if (!_manifest.CanConfirm)
        {
            SetStatus(
                _manifest.Format == "playlist" && _manifest.Playlist?.LocalFileOnly == true
                    ? "本地直播清单请通过 IPTV 页面添加文件。"
                    : "当前内容暂不可导入。",
                true);
            return;
        }

        if (!ImportHttpAllowed)
        {
            SetStatus("请先勾选“允许明文 HTTP”。", true);
            return;
        }

        if (!SelectionIsValid)
        {
            SetStatus("请至少选择一个可用站点或直播源。", true);
            return;
        }

        var collected = CollectSettings(_importEditors);
        if (!collected.Ok)
        {
            SetStatus(collected.Error ?? "设置项无效。", true);
            return;
        }

        var name = DisplayNameBox.Text.Trim();
        SetBusy(true);
        SetStatus("正在导入…");
        var result = await CustomSourceClient.ConfirmAsync(
            CustomSourceClient.DataDir,
            _stagingId,
            name,
            collected.Settings,
            _selectedSites.ToList(),
            _selectedLives.ToList(),
            AllowHttpCheck.IsChecked == true,
            null);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!result.Ok)
        {
            if (result.IsKeyError)
            {
                SetStatus("无法导入该来源：" + result.ErrorMessage, true);
                return;
            }

            if (result.IsHttpConfirmError && ConfirmAllowHttp("确认导入需要允许明文 HTTP。"))
            {
                OnConfirmClick(sender, e);
                return;
            }

            SetStatus((result.IsInteractionRequired ? "导入需要原站交互或验证：" : "导入失败：") + result.ErrorMessage, true);
            return;
        }

        var data = result.Data!;
        if (data.SourceConfig is { } returned)
        {
            await FinishImportAsync(returned, data, name);
            return;
        }

        // 直播清单 / 仅勾选直播源：核心把订阅交给 IPTV，不创建点播源。
        var liveText = FormatLiveImport(data.LiveImport, data.LiveName, data.LiveChannelCount);
        ResultMessage = liveText;
        _completed = true;
        SetStatus(liveText);
        UpdateImportControlStates();
    }

    private async Task FinishImportAsync(
        SourceConfig returned, CustomConfirmResult data, string name)
    {
        var dataDir = CustomSourceClient.DataDir;
        var config = returned with
        {
            Kind = "custom",
            DataDir = string.IsNullOrWhiteSpace(returned.DataDir) ? dataDir : returned.DataDir,
        };
        config = config with { Credential = null };

        var settings = AppServices.Instance.Settings;
        var oldLast = settings.LastSourceId;
        settings.Sources.RemoveAll(source => source.Id == config.Id);
        settings.Sources.Add(config);

        var privacyOn = PrivacyCheck.IsChecked == true;
        if (privacyOn)
        {
            var record = BuildPrivacyRecord(PrivacyPasswordBox.Password);
            settings.PrivacySources[config.Id] = record;
            if (settings.LastSourceId == config.Id)
                settings.LastSourceId = "all";
        }
        else
        {
            settings.PrivacySources.Remove(config.Id);
            settings.LastSourceId = config.Id;
        }

        if (!settings.Save())
        {
            settings.Sources.RemoveAll(source => source.Id == config.Id);
            settings.PrivacySources.Remove(config.Id);
            settings.LastSourceId = oldLast;
            SetStatus("保存本机设置失败：" + (settings.LastSaveError ?? "无法写入"), true);
            return;
        }

        ImportedSourceId = config.Id;
        var liveExtra = data.LiveImport is { } live &&
                        (live.Added.Count > 0 || live.Skipped.Count > 0 || live.Errors.Count > 0)
            ? " " + FormatLiveImport(live, data.LiveName, data.LiveChannelCount)
            : string.Empty;
        ResultMessage = $"已导入自定义源「{config.Name}」。" + liveExtra;
        _completed = true;

        var connected = true;
        if (_reconnect is not null)
        {
            var (ok, error) = await _reconnect();
            if (_closed)
            {
                return;
            }

            connected = ok;
            if (!ok)
            {
                ImportConnected = false;
                ResultMessage = $"已导入自定义源「{config.Name}」，但连接失败：{error ?? "未知错误"}。可稍后在管理页刷新。";
                SetStatus(ResultMessage, true);
                UpdateImportControlStates();
                return;
            }
        }

        ImportConnected = connected;
        SetStatus(ResultMessage);
        DialogResult = true;
    }

    private static string FormatLiveImport(
        CustomLiveImport? liveImport, string? liveName, int? channelCount)
    {
        var head = string.IsNullOrWhiteSpace(liveName)
            ? string.Empty
            : $"直播订阅「{liveName}」：";
        if (liveImport is null)
        {
            return head + (channelCount is int count ? $"{count} 个频道已导入。" : "直播订阅已导入。");
        }

        var parts = new List<string>();
        if (liveImport.Added.Count > 0)
        {
            parts.Add($"新增 {liveImport.Added.Count} 个直播订阅");
        }

        if (liveImport.Skipped.Count > 0)
        {
            var detail = string.Join("；", liveImport.Skipped.Take(3).Select(item =>
                $"{item.Name}: {item.Reason}"));
            parts.Add($"跳过 {liveImport.Skipped.Count} 个：{detail}" +
                      (liveImport.Skipped.Count > 3 ? " …" : string.Empty));
        }

        if (liveImport.Errors.Count > 0)
        {
            var detail = string.Join("；", liveImport.Errors.Take(3).Select(item =>
                $"{item.Name}: {item.Error}"));
            parts.Add($"失败 {liveImport.Errors.Count} 个：{detail}" +
                      (liveImport.Errors.Count > 3 ? " …" : string.Empty));
        }

        if (channelCount is int channels)
        {
            parts.Add($"{channels} 个频道");
        }

        var body = parts.Count > 0 ? string.Join("；", parts) : "没有新增直播订阅。";
        return head + body;
    }

    // —— 管理：读取与渲染 ——

    private SourceConfig? CurrentSource() =>
        _editing is null
            ? null
            : AppServices.Instance.Settings.Sources.FirstOrDefault(source => source.Id == _editing.Id);

    private async Task LoadManageAsync()
    {
        if (_editing is null)
        {
            return;
        }

        ManagePrivacyCheck.IsChecked = AppServices.Instance.Settings.PrivacySources.ContainsKey(_editing.Id);
        OnManagePrivacyCheckChanged(this, new RoutedEventArgs());

        // 显示名称与代理都存在本机源配置里（SourceConfig），不在实例状态里。
        var stored = AppServices.Instance.Settings.Sources
            .FirstOrDefault(source => source.Id == _editing.Id);
        ManageNameBox.Text = stored?.Name ?? _editing.Name;
        ManageProxyBox.Text = stored?.Proxy ?? string.Empty;

        SetBusy(true);
        SetStatus("正在读取自定义源信息…");
        var info = await CustomSourceClient.InstanceInfoAsync(
            CustomSourceClient.DataDir, _editing.Id, _editing.Base);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!info.Ok)
        {
            SetStatus("读取实例信息失败：" + info.ErrorMessage, true);
            RenderManage(null);
            return;
        }

        RenderManage(info.Data!.Manifest, info.Data);
        SetStatus("就绪。");
    }

    private void RenderManage(CustomManifest? manifest, CustomInstanceInfo? info = null)
    {
        if (info is not null)
        {
            _instanceInfo = info;
            _manageEnabledSites = new HashSet<string>(info.EnabledSites, StringComparer.Ordinal);
        }
        else if (manifest is null)
        {
            _instanceInfo = null;
            _manageEnabledSites.Clear();
        }
        else if (_instanceInfo is not null)
        {
            _instanceInfo = _instanceInfo with { Manifest = manifest };
        }

        _manifest = manifest;
        ManageInfoHost.Children.Clear();
        if (manifest is null)
        {
            AddInfoRow(ManageInfoHost, "状态", "找不到实例或资产记录；无法编辑或刷新，只能删除来源。");
        }
        else
        {
            FillSummary(ManageInfoHost, manifest);
        }

        var hasHttp = manifest?.Permissions.Http == true;
        var fields = manifest?.SettingsFields ?? Array.Empty<CustomSettingField>();
        var hasTvBox = manifest?.Format == "tvbox";
        var showSettings = manifest is not null && (fields.Count > 0 || hasHttp || hasTvBox);
        ManageSettingsPanel.Visibility = showSettings ? Visibility.Visible : Visibility.Collapsed;
        if (showSettings && manifest is not null)
        {
            _manageEditors = BuildSettingsForm(fields, ManageSettingsHost, _instanceInfo?.Settings);
            var confirmedHttp = _instanceInfo?.AllowHttpConfirmed ?? false;
            var keep = ManageAllowHttpCheck.Visibility == Visibility.Visible
                ? ManageAllowHttpCheck.IsChecked == true
                : confirmedHttp;
            ManageAllowHttpCheck.Visibility = hasHttp ? Visibility.Visible : Visibility.Collapsed;
            ManageAllowHttpCheck.IsChecked = hasHttp && keep;
            ManageTvBoxPanel.Visibility = hasTvBox ? Visibility.Visible : Visibility.Collapsed;
            if (hasTvBox)
            {
                BuildManageTvBoxSites();
            }
            else
            {
                ManageTvBoxSitesHost.Children.Clear();
                ManageTvBoxLivesText.Text = string.Empty;
            }
        }
        else
        {
            ManageSettingsHost.Children.Clear();
            _manageEditors = new List<SettingEditor>();
            ManageAllowHttpCheck.Visibility = Visibility.Collapsed;
            ManageTvBoxPanel.Visibility = Visibility.Collapsed;
            ManageTvBoxSitesHost.Children.Clear();
            ManageTvBoxLivesText.Text = string.Empty;
        }

        ReplacePanel.Visibility = manifest is not null ? Visibility.Visible : Visibility.Collapsed;
        ManageActionsPanel.Visibility = Visibility.Visible;
        UpdateManageControls();
    }

    private void BuildManageTvBoxSites()
    {
        ManageTvBoxSitesHost.Children.Clear();
        var sites = _instanceInfo?.TvBoxSites ?? Array.Empty<CustomTvBoxInstanceSite>();
        foreach (var site in sites)
        {
            var supported = site.Status == "supported";
            var content = new StackPanel();
            var title = new TextBlock
            {
                Text = site.Name + (site.Key.Length > 0 ? "  ·  " + site.Key : string.Empty),
                FontSize = 12.5,
                TextTrimming = TextTrimming.CharacterEllipsis,
            };
            title.SetResourceReference(TextBlock.ForegroundProperty, supported ? "TextBrush" : "MutedBrush");
            content.Children.Add(title);

            var metaParts = new List<string> { $"类型 {site.Type}" };
            if (site.Searchable) metaParts.Add("可搜索");
            if (site.QuickSearch) metaParts.Add("快捷搜索");
            if (site.Filterable) metaParts.Add("可筛选");
            if (site.Http) metaParts.Add("明文 HTTP");
            var meta = new TextBlock
            {
                Text = string.Join(" · ", metaParts),
                FontSize = 11.5,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 2, 0, 0),
            };
            meta.SetResourceReference(TextBlock.ForegroundProperty, site.Http ? "DangerBrush" : "FaintBrush");
            content.Children.Add(meta);

            if (!supported && site.Reason.Length > 0)
            {
                var reason = new TextBlock
                {
                    Text = "不支持：" + site.Reason,
                    FontSize = 11.5,
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 2, 0, 0),
                };
                reason.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
                content.Children.Add(reason);
            }

            var check = new CheckBox
            {
                Content = content,
                IsEnabled = supported,
                IsChecked = supported && _manageEnabledSites.Contains(site.Key),
                Margin = new Thickness(0, 2, 0, 2),
            };
            if (supported)
            {
                var key = site.Key;
                check.Checked += (_, _) =>
                {
                    _manageEnabledSites.Add(key);
                    UpdateManageTvBoxHint();
                };
                check.Unchecked += (_, _) =>
                {
                    _manageEnabledSites.Remove(key);
                    UpdateManageTvBoxHint();
                };
            }

            ManageTvBoxSitesHost.Children.Add(check);
        }

        var lives = _instanceInfo?.TvBoxLives ?? Array.Empty<CustomTvBoxLive>();
        if (lives.Count > 0)
        {
            var enabled = _instanceInfo?.EnabledLives ?? Array.Empty<int>();
            var names = lives
                .Where(live => enabled.Contains(live.Index) && live.Status == "validate")
                .Select(live => live.Name.Length > 0 ? live.Name : $"直播源 {live.Index + 1}")
                .ToList();
            ManageTvBoxLivesText.Text = names.Count > 0
                ? "已启用：" + string.Join("、", names)
                : "未启用直播";
        }
        else
        {
            ManageTvBoxLivesText.Text = string.Empty;
        }

        UpdateManageTvBoxHint();
    }

    private void UpdateManageTvBoxHint()
    {
        var sites = _instanceInfo?.TvBoxSites ?? Array.Empty<CustomTvBoxInstanceSite>();
        var supported = sites.Count(site => site.Status == "supported");
        var enabled = sites.Count(site => site.Status == "supported" &&
                                         _manageEnabledSites.Contains(site.Key));
        var defaultSite = _instanceInfo?.DefaultSite;
        ManageTvBoxHint.Text =
            $"已启用 {enabled}/{supported} · 默认 {((string.IsNullOrWhiteSpace(defaultSite) ? "自动" : defaultSite))}";
    }

    private void UpdateManageControls()
    {
        if (!_isManage)
        {
            return;
        }

        var hasManifest = _manifest is not null;
        ManageRefreshButton.IsEnabled = !_busy && hasManifest;
        DeleteCustomButton.IsEnabled = !_busy && _editing is not null;
        ManageSaveSettingsButton.IsEnabled = !_busy && hasManifest &&
                                             ManageSettingsPanel.Visibility == Visibility.Visible;
        // 统一保存按钮常亮：不在忙、来源仍在、名称非空就可点；有无改动不再
        // 控制启停，无改动时点击给状态提示说明（判据见 CustomSourceSaveRules）。
        var current = _editing is null
            ? null
            : AppServices.Instance.Settings.Sources.FirstOrDefault(source => source.Id == _editing.Id);
        ManageSaveButton.IsEnabled = CustomSourceSaveRules.CanClickSave(
            _busy, current is not null, ManageNameBox.Text);
    }

    private void UpdateManageAfterReconnect()
    {
        UpdateManageControls();
    }

    private async Task ReloadInstanceInfoAsync()
    {
        if (_editing is null || _closed)
        {
            return;
        }

        var info = await CustomSourceClient.InstanceInfoAsync(
            CustomSourceClient.DataDir, _editing.Id, _editing.Base);
        if (_closed || !info.Ok)
        {
            return;
        }

        RenderManage(info.Data!.Manifest, info.Data);
    }

    private bool UpdateStoredSource(Func<SourceConfig, SourceConfig> update)
    {
        if (_editing is null)
        {
            return false;
        }

        var settings = AppServices.Instance.Settings;
        var index = settings.Sources.FindIndex(source => source.Id == _editing.Id);
        if (index < 0)
        {
            SetStatus("这个来源已经不存在。", true);
            return false;
        }

        var previous = settings.Sources[index];
        settings.Sources[index] = update(previous);
        if (settings.Save())
        {
            return true;
        }

        settings.Sources[index] = previous;
        SetStatus("保存本机设置失败：" + (settings.LastSaveError ?? "无法写入"), true);
        return false;
    }

    // —— 管理：设置 / 刷新 / 替换 / 删除 ——

    private async void OnManageSaveSettingsClick(object sender, RoutedEventArgs e)
    {
        if (_busy || _editing is null || _manifest is null)
        {
            return;
        }

        var collected = CollectSettings(_manageEditors);
        if (!collected.Ok)
        {
            SetStatus(collected.Error ?? "设置项无效。", true);
            return;
        }

        bool? allowHttp = _manifest.Permissions.Http ? ManageAllowHttpCheck.IsChecked == true : null;
        IReadOnlyList<string>? enabledSites = null;
        string? defaultSite = null;
        IReadOnlyList<string>? hiddenSites = null;
        if (_manifest.Format == "tvbox" && _instanceInfo is not null)
        {
            var supported = _instanceInfo.TvBoxSites
                .Where(site => site.Status == "supported" &&
                               _manageEnabledSites.Contains(site.Key))
                .Select(site => site.Key)
                .ToList();
            enabledSites = supported;
            defaultSite = _instanceInfo.DefaultSite;
            hiddenSites = _instanceInfo.HiddenSites;
        }

        SetBusy(true);
        SetStatus("正在保存设置…");
        var result = await CustomSourceClient.UpdateSettingsAsync(
            CustomSourceClient.DataDir, _editing.Base, _editing.Id, collected.Settings,
            confirmHosts: false, allowHttpConfirmed: allowHttp,
            enabledSites: enabledSites, defaultSite: defaultSite, hiddenSites: hiddenSites);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!result.Ok && result.IsConfirmRequiredError)
        {
            var confirmed = ConfirmDialog.Ask(
                this,
                "重新确认授权域名",
                result.ErrorMessage + "\n\n站点地址改变会新增授权域名，确认后才会保存。",
                "允许并保存",
                danger: true);
            if (!confirmed)
            {
                SetStatus("已取消保存设置。");
                return;
            }

            SetBusy(true);
            result = await CustomSourceClient.UpdateSettingsAsync(
                CustomSourceClient.DataDir, _editing.Base, _editing.Id, collected.Settings,
                confirmHosts: true, allowHttpConfirmed: allowHttp,
                enabledSites: enabledSites, defaultSite: defaultSite, hiddenSites: hiddenSites);
            if (_closed)
            {
                return;
            }

            SetBusy(false);
        }

        if (!result.Ok)
        {
            SetStatus("保存设置失败：" + result.ErrorMessage, true);
            return;
        }

        if (result.Data?.Manifest is { } manifest)
        {
            if (_instanceInfo is not null)
            {
                _instanceInfo = _instanceInfo with
                {
                    Manifest = manifest,
                    Settings = collected.Settings,
                    AllowHttpConfirmed = allowHttp ?? _instanceInfo.AllowHttpConfirmed,
                    EnabledSites = enabledSites ?? _instanceInfo.EnabledSites,
                };
            }

            RenderManage(manifest);
        }

        var privacyOn = ManagePrivacyCheck.IsChecked == true;
        if (privacyOn)
        {
            var record = BuildPrivacyRecord(ManagePrivacyPasswordBox.Password);
            AppServices.Instance.Settings.PrivacySources[_editing!.Id] = record;
            if (AppServices.Instance.Settings.LastSourceId == _editing.Id)
                AppServices.Instance.Settings.LastSourceId = "all";
        }
        else
        {
            AppServices.Instance.Settings.PrivacySources.Remove(_editing!.Id);
        }
        AppServices.Instance.Settings.Save();

        SetStatus("设置已保存，正在重新连接…");
        var (ok, error) = await ReconnectFromDialogAsync();
        if (_closed)
        {
            return;
        }

        UpdateManageAfterReconnect();
        SetStatus(ok ? "设置已保存并生效。" : "设置已保存，但连接失败：" + (error ?? "未知错误"), error: !ok);
    }

    /// <summary>
    /// 统一保存：替换面板有已选文件时先处理替换分支（保存纳入替换，不进
    /// 名称 / 代理保存）；否则把显示名称与 HTTP 代理一次写进本机源配置
    /// （与其他源类型编辑弹层同形态：一个保存按钮保存全部源级字段），保存后
    /// 重连生效。以设置里的最新配置为基准，两个字段一次写入，不互相覆盖。
    /// 按钮常亮：无改动时点击给状态提示，不静默。
    /// </summary>
    private async void OnManageSaveClick(object sender, RoutedEventArgs e)
    {
        if (_busy || _editing is null)
        {
            return;
        }

        var name = (ManageNameBox.Text ?? string.Empty).Trim();
        var proxy = (ManageProxyBox.Text ?? string.Empty).Trim();
        var current = AppServices.Instance.Settings.Sources
            .FirstOrDefault(source => source.Id == _editing.Id);
        var action = CustomSourceSaveRules.DecideSaveAction(
            busy: _busy,
            hasReplaceFile: _manifest is not null && !string.IsNullOrWhiteSpace(ReplacePathBox.Text),
            nameDraft: name,
            currentExists: current is not null,
            fieldsChanged: current is not null &&
                           (name != current.Name ||
                            proxy != (current.Proxy ?? string.Empty).Trim()));

        switch (action)
        {
            case CustomSourceSaveRules.SaveAction.Replace:
                // 保存纳入替换：替换分支处理完即返回，不进名称 / 代理保存；
                // 校验与反馈沿用替换流程自身链路，点保存一步完成替换。
                await ApplyReplacementAsync();
                return;
            case CustomSourceSaveRules.SaveAction.EmptyName:
                SetStatus("显示名称不能为空。", true);
                return;
            case CustomSourceSaveRules.SaveAction.Missing:
                SetStatus("这个来源已经不存在。", true);
                return;
            case CustomSourceSaveRules.SaveAction.NoChanges:
                // 保存门常亮：无改动时点击不静默，给状态提示说明原因。
                SetStatus("尚无改动，无需保存。");
                return;
            case CustomSourceSaveRules.SaveAction.Blocked:
                return;
            case CustomSourceSaveRules.SaveAction.SaveFields:
                break;
        }

        if (!UpdateStoredSource(source => source with { Name = name, Proxy = proxy }))
        {
            return;
        }

        ManageNameBox.Text = name;
        ManageProxyBox.Text = proxy;
        UpdateManageControls();

        // 保存成功即关闭弹层：重连仍按原链路在回调里执行，回调自身会刷新
        // 服务器页的源列表与状态栏，保存结果在全局体现；弹层已关，不再铺
        // 弹层内的最终状态。
        Close();
        await ReconnectFromDialogAsync();
    }

    private async void OnManageRefreshClick(object sender, RoutedEventArgs e)
    {
        if (_busy || _editing is null || _manifest is null)
        {
            return;
        }

        var allowHttp = _manifest.Permissions.Http && ManageAllowHttpCheck.IsChecked == true;
        var confirmChanges = false;
        var confirmRemoved = false;
        CustomRefreshResult? applied = null;
        for (var attempt = 0; attempt < 4; attempt++)
        {
            SetBusy(true);
            SetStatus(attempt == 0 ? "正在刷新订阅…" : "正在应用已确认的更新…");
            var result = await CustomSourceClient.RefreshAsync(
                CustomSourceClient.DataDir, _editing.Base, allowHttp, null,
                confirmChanges, confirmRemoved, null);
            if (_closed)
            {
                return;
            }

            SetBusy(false);
            if (!result.Ok)
            {
                ShowRefreshError(result);
                return;
            }

            var next = result.Data!;
            if (!next.RequiresConfirmation)
            {
                applied = next;
                break;
            }

            if (next.Changes.Count > 0 && !confirmChanges)
            {
                var message = "订阅内容发生变化：\n" +
                              string.Join("\n", next.Changes.Select(change => "· " + change)) +
                              "\n\n确认后才会替换当前版本；失败会保留旧版本。";
                if (!ConfirmDialog.Ask(this, "更新自定义源？", message, "确认更新", danger: true))
                {
                    SetStatus("已取消更新，保留当前内容。");
                    return;
                }

                confirmChanges = true;
                continue;
            }

            if (next.RemovedSites.Count > 0 && !confirmRemoved)
            {
                var removed = next.RemovedSites.Take(30).ToList();
                var removedMessage = "更新后以下已启用站点会消失：\n" +
                                     string.Join("\n", removed.Select(item => "· " + item)) +
                                     (next.RemovedSites.Count > removed.Count
                                         ? $"\n… 共 {next.RemovedSites.Count} 个"
                                         : string.Empty) +
                                     "\n\n不会自动换源；确认后才会应用更新。";
                if (!ConfirmDialog.Ask(this, "已启用站点消失", removedMessage, "仍然更新", danger: true))
                {
                    SetStatus("已取消更新，保留当前内容。");
                    return;
                }

                confirmRemoved = true;
                continue;
            }

            SetStatus("刷新需要确认，但核心没有给出可应用的变化。");
            return;
        }

        if (applied is null)
        {
            SetStatus("刷新未完成。");
            return;
        }

        var data = applied;
        if (data.Manifest is { } manifest)
        {
            _manifest = manifest;
            RenderManage(manifest);
        }

        if (data.UpToDate)
        {
            SetStatus("订阅内容已是最新。");
            return;
        }

        if (!data.Updated)
        {
            SetStatus("刷新完成。");
            return;
        }

        var changes = data.Changes.Count > 0
            ? "变化：" + string.Join("；", data.Changes)
            : "内容已更新。";
        await ReloadInstanceInfoAsync();
        if (_closed)
        {
            return;
        }

        SetStatus("订阅已更新，" + changes + "，正在重新连接…");
        var (ok, error) = await ReconnectFromDialogAsync();
        if (_closed)
        {
            return;
        }

        UpdateManageAfterReconnect();
        SetStatus(ok ? "订阅已更新并重新连接。" : "订阅已更新，但连接失败：" + (error ?? "未知错误"), error: !ok);
    }

    private void ShowRefreshError(CustomResult<CustomRefreshResult> result)
    {
        if (result.IsKeyError)
        {
            SetStatus("无法刷新该来源：" + result.ErrorMessage, true);
            return;
        }

        SetStatus((result.IsInteractionRequired ? "刷新需要原站交互或验证：" : "刷新失败：") + result.ErrorMessage, true);
    }

    private void OnReplaceBrowseClick(object sender, RoutedEventArgs e) => PickReplaceFile();

    private void PickReplaceFile()
    {
        var dialog = new Microsoft.Win32.OpenFileDialog
        {
            Title = "选择替换自定义源的文件",
            InitialDirectory = InitialCustomSourceDirectory(),
            Filter = "自定义源文件|*.js;*.json;*.enc;*.m3u;*.m3u8;*.txt|所有文件|*.*",
            CheckFileExists = true,
        };
        if (dialog.ShowDialog(this) == true)
        {
            RememberCustomSourceFolder(dialog.FileName);
            SetReplaceFilePath(dialog.FileName);
        }
    }

    /// <summary>
    /// 替换文件确定的公共入口：文件对话框返回与拖入路径都经这里写入路径框，
    /// 随后自动解析文件内容做预览；重新选择时先清掉旧预览再重新解析。
    /// </summary>
    private void SetReplaceFilePath(string path)
    {
        ReplacePathBox.Text = path;
        SetStatus("已选择替换文件：" + Path.GetFileName(path));
        UpdateManageControls();
        _ = PreviewReplaceFileAsync();
    }

    /// <summary>
    /// 清掉替换预览；版本号一并推进，在途的解析结果回来时作废，
    /// busy 状态交给接手的新一次解析。
    /// </summary>
    private void ClearReplacePreview()
    {
        ++_replacePreviewVersion;
        ReplacePreviewPanel.Visibility = Visibility.Collapsed;
        ReplaceInfoHost.Children.Clear();
    }

    /// <summary>
    /// 解析替换文件内容并展示 manifest 摘要（声明名称 / 格式协议 / 作者 /
    /// 版本 / 指纹）；解析失败、加密占位、无法暂存走状态栏错误提示。
    /// 这里只读不写：替换动作仍由保存触发，确认门在替换流程内。
    /// </summary>
    private async Task PreviewReplaceFileAsync()
    {
        if (_editing is null || _closed)
        {
            return;
        }

        ClearReplacePreview();
        var version = _replacePreviewVersion;
        var path = ReplacePathBox.Text.Trim();
        if (path.Length == 0 || !File.Exists(path))
        {
            return;
        }

        var allowHttp = _manifest?.Permissions.Http == true && ManageAllowHttpCheck.IsChecked == true;
        SetBusy(true);
        SetStatus("正在解析替换文件…");
        var preview = await CustomSourceClient.PreviewFileAsync(
            CustomSourceClient.DataDir, path, null, allowHttp, "");
        if (_closed || version != _replacePreviewVersion)
        {
            // 窗口已关闭，或已有更新的解析在途：busy 由在途的那次收尾。
            return;
        }

        SetBusy(false);
        if (!preview.Ok)
        {
            SetStatus("解析替换文件失败：" + preview.ErrorMessage, true);
            return;
        }

        if (preview.Data!.IsEncryptedPlaceholder)
        {
            SetStatus("无法打开该源文件。", true);
            return;
        }

        if (string.IsNullOrEmpty(preview.Data.StagingId))
        {
            SetStatus("该文件无法暂存为可替换的来源。", true);
            return;
        }

        ApplyReplacePreview(preview.Data);
    }

    /// <summary>把替换文件的 manifest 摘要写进预览区。</summary>
    private void ApplyReplacePreview(CustomManifest manifest)
    {
        ReplaceInfoHost.Children.Clear();
        if (manifest.DisplayName.Length > 0)
        {
            AddInfoRow(ReplaceInfoHost, "声明名称", manifest.DisplayName);
        }

        var typeLine = FormatLabel(manifest.Format);
        if (manifest.Api.Length > 0)
        {
            typeLine += " · 协议 " + manifest.Api;
        }

        AddInfoRow(ReplaceInfoHost, "类型", typeLine);
        if (manifest.Author.Length > 0)
        {
            AddInfoRow(ReplaceInfoHost, "作者", manifest.Author);
        }

        if (manifest.Version.Length > 0)
        {
            AddInfoRow(ReplaceInfoHost, "版本",
                manifest.Version.StartsWith('v') ? manifest.Version : "v" + manifest.Version);
        }

        if (manifest.Fingerprint.Length > 0)
        {
            AddInfoRow(ReplaceInfoHost, "文件指纹", manifest.Fingerprint);
        }

        ReplacePreviewPanel.Visibility = Visibility.Visible;
        SetStatus("文件内容已解析；保存后将用该文件替换来源内容。");
    }

    /// <summary>
    /// 替换主体：读取替换面板选中的文件，走预览 → 应用 → 刷新重连的
    /// 完整链路；统一保存（保存纳入替换）调用。调用方需先做好 _busy /
    /// _editing / _manifest 守卫；核心报出待应用变更时直接应用，不弹
    /// 用户确认对话框。
    /// </summary>
    private async Task ApplyReplacementAsync()
    {
        if (_editing is null || _manifest is null)
        {
            return;
        }

        var path = ReplacePathBox.Text.Trim();
        if (path.Length == 0)
        {
            SetStatus("请先选择要替换的本地文件。", true);
            return;
        }

        if (!File.Exists(path))
        {
            SetStatus("文件不存在：" + path, true);
            return;
        }

        var allowHttp = _manifest.Permissions.Http && ManageAllowHttpCheck.IsChecked == true;
        SetBusy(true);
        SetStatus("正在读取并比对替换文件…");
        var preview = await CustomSourceClient.PreviewFileAsync(
            CustomSourceClient.DataDir, path, null, allowHttp, "");
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!preview.Ok)
        {
            SetStatus("替换文件预览失败：" + preview.ErrorMessage, true);
            return;
        }

        if (preview.Data!.IsEncryptedPlaceholder)
        {
            SetStatus("无法打开替换的源文件。", true);
            return;
        }

        var stagingId = preview.Data.StagingId;
        if (string.IsNullOrEmpty(stagingId))
        {
            SetStatus("替换文件无法暂存。", true);
            return;
        }

        // 一步替换：核心一次性按已确认口径提交，核心报出待应用变更时
        // 也不弹用户确认对话框，直接应用。
        SetBusy(true);
        SetStatus("正在替换内容…");
        var update = await CustomSourceClient.UpdateAssetAsync(
            CustomSourceClient.DataDir, _editing.Base, stagingId, confirmChanges: true, null);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!update.Ok)
        {
            SetStatus("替换失败：" + update.ErrorMessage, true);
            return;
        }

        // 防御：与 macOS 同口径——核心回报未实际替换时显式报错，
        // 不静默走成功链误报「内容已替换」。
        if (update.Data is { Updated: false })
        {
            SetStatus("替换失败：核心未完成替换。", true);
            return;
        }

        if (update.Data?.Manifest is { } manifest)
        {
            _manifest = manifest;
            RenderManage(manifest);
        }

        ReplacePathBox.Text = string.Empty;
        ClearReplacePreview();

        // 替换已落盘：关闭弹层，后台链（实例刷新 + 重连）在弹层关闭后继续
        // 跑、不随关闭中止；重连回调自身会刷新服务器页的源列表与状态栏，
        // 替换结果在全局体现。变更列表随弹层关闭不再展示。
        _ = RunReplaceFollowUpAsync();
        Close();
    }

    /// <summary>
    /// 替换后的后台链：实例信息刷新 + 重连。不占 busy；弹层关闭后不随关闭
    /// 中止——重连回调自身会刷新服务器页的源列表与状态栏，结果在全局体现；
    /// 弹层内的局部状态更新只在弹层仍打开时铺。
    /// </summary>
    private async Task RunReplaceFollowUpAsync()
    {
        try
        {
            await ReloadInstanceInfoAsync();

            if (_reconnect is null)
            {
                if (!_closed)
                {
                    UpdateManageAfterReconnect();
                }

                return;
            }

            // 重连不因弹层关闭而中止：关弹层在成功后会发生，这里必须跑完，
            // 否则源状态不更新。回调自身更新服务器页，弹层关闭后结果照旧
            // 在全局体现。
            var (ok, error) = await _reconnect();
            if (_closed)
            {
                return;
            }

            UpdateManageAfterReconnect();
            SetStatus(ok
                ? "内容已替换并重新连接。"
                : "内容已替换，但连接失败：" + (error ?? "未知错误"), error: !ok);
        }
        catch (Exception ex)
        {
            if (!_closed)
            {
                SetStatus("内容已替换，但后台刷新 / 重连失败：" + ex.Message, true);
            }
        }
    }

    private async void OnDeleteClick(object sender, RoutedEventArgs e)
    {
        if (_busy || _editing is null)
        {
            return;
        }

        var confirmed = ConfirmDialog.Ask(
            this,
            "删除自定义源",
            $"删除自定义源「{CurrentSource()?.Name ?? _editing.Name}」？\n" +
            "将删除本机实例数据和资产文件。\n" +
            "直播页已有订阅不受影响。",
            "删除",
            danger: true);
        if (!confirmed)
        {
            return;
        }

        SetBusy(true);
        SetStatus("正在删除…");
        var result = await CustomSourceClient.RemoveInstanceAsync(
            CustomSourceClient.DataDir, _editing.Id, _editing.Base);
        if (_closed)
        {
            return;
        }

        SetBusy(false);
        if (!result.Ok)
        {
            SetStatus("删除失败：" + result.ErrorMessage, true);
            return;
        }

        var settings = AppServices.Instance.Settings;
        CustomSourceClient.RemoveStoredSource(settings, _editing.Id);
        if (!settings.Save())
        {
            SetStatus("实例已清理，但保存本机设置失败：" + (settings.LastSaveError ?? "无法写入"), true);
            return;
        }

        ResultMessage = "已删除自定义源。";
        _completed = true;
        if (_reconnect is not null)
        {
            SetBusy(true);
            SetStatus("已删除，正在重新连接其它来源…");
            await _reconnect();
            if (_closed)
            {
                return;
            }
        }

        DialogResult = true;
    }

    private async Task<(bool Ok, string? Error)> ReconnectFromDialogAsync()
    {
        if (_reconnect is null)
        {
            return (true, null);
        }

        SetBusy(true);
        var result = await _reconnect();
        if (!_closed)
        {
            SetBusy(false);
        }

        return result;
    }

    private PrivacySourceRecord BuildPrivacyRecord(string password)
    {
        if (string.IsNullOrEmpty(password))
        {
            return PrivacyPasswordHasher.Passwordless();
        }

        return PrivacyPasswordHasher.Create(password, PrivacyIterations);
    }

    private void OnPrivacyCheckChanged(object sender, RoutedEventArgs e)
    {
        PrivacyPasswordLabel.Visibility = PrivacyCheck.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
        PrivacyPasswordBox.Visibility = PrivacyCheck.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
        if (PrivacyCheck.IsChecked != true) PrivacyPasswordBox.Password = "";
    }

    private void OnManagePrivacyCheckChanged(object sender, RoutedEventArgs e)
    {
        ManagePrivacyPasswordLabel.Visibility = ManagePrivacyCheck.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
        ManagePrivacyPasswordBox.Visibility = ManagePrivacyCheck.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
        if (ManagePrivacyCheck.IsChecked != true) ManagePrivacyPasswordBox.Password = "";
    }
}
