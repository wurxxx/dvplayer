using System.IO;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Windows;
using System.Windows.Controls;
using DvPlayer.Services;

namespace DvPlayer.Views.Sync;

/// <summary>设置页「WebDAV 同步」卡：远端、口令、同步项清单。</summary>
public partial class SyncSettingsCard : UserControl
{
    private static readonly JsonSerializerOptions Json = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull,
    };

    private sealed record Category(
        string Id, string Title, string Detail, bool Risky,
        string[] Sections, bool DefaultOn);

    private static readonly Category[] Categories =
    {
        new("servers", "服务器配置", "Emby / 飞牛 / Plex 等地址、用户名与线路",
            false, new[] { "sources" }, true),
        new("libraries", "媒体库与显示偏好", "首页库顺序、别名、封面风格、每页条数",
            false, new[] { "libraries", "preferences" }, true),
        new("player", "播放、字幕与弹幕", "续播、预加载、字幕样式、弹幕设置",
            false, new[] { "playback", "subtitles", "danmaku" }, true),
        new("history", "观看记录 / 进度", "本机本地、STRM、网盘源的进度文件",
            false, new[] { "history" }, true),
        new("scrapes", "刮削数据（NFO / 海报）", "手动刮削的元数据与本地缓存，可能较大",
            false, new[] { "scrapes" }, true),
        new("strm", "STRM 库定义", "STRM 文件夹路径与联网刮削开关",
            false, new[] { "strmLibraries" }, true),
        new("cloudAuth", "网盘登录态", "115 / 夸克 Cookie，默认不同步，风险最高",
            true, new[] { "cloudAuth" }, false),
    };

    private readonly Dictionary<string, CheckBox> _checks = new();

    public SyncSettingsCard()
    {
        InitializeComponent();
        Loaded += (_, _) => LoadSettings();
    }

    private void LoadSettings()
    {
        var settings = AppServices.Instance.Settings;
        RemoteUrlBox.Text = settings.SyncRemoteUrl ?? "";
        UserBox.Text = settings.SyncUsername ?? "";
        PasswordBox.Password = settings.SyncPassword ?? "";
        PassphraseBox.Password = settings.SyncPassphrase ?? "";
        CredentialsCheck.IsChecked = settings.SyncIncludeCredentials ?? true;

        _checks.Clear();
        CategoryPanel.Children.Clear();
        var selected = settings.SyncCategories?.ToHashSet(StringComparer.Ordinal)
                       ?? Categories.Where(c => c.DefaultOn).Select(c => c.Id).ToHashSet();
        foreach (var category in Categories)
        {
            var check = new CheckBox
            {
                Content = category.Title,
                IsChecked = selected.Contains(category.Id),
                FontSize = 12.5,
                Margin = new Thickness(20, 4, 0, 0),
                ToolTip = category.Detail + (category.Risky ? "\n默认不同步，风险最高。" : ""),
            };
            if (category.Risky)
            {
                check.Foreground = (System.Windows.Media.Brush)FindResource("FaintBrush");
            }
            check.Checked += (_, _) => { CredentialsCheck.Visibility = VisibleForServers(); };
            check.Unchecked += (_, _) => { CredentialsCheck.Visibility = VisibleForServers(); };
            _checks[category.Id] = check;
            CategoryPanel.Children.Add(check);
        }
        CredentialsCheck.Visibility = VisibleForServers();
        RefreshScrapeStats();
    }

    private Visibility VisibleForServers() =>
        IsChecked("servers") ? Visibility.Visible : Visibility.Collapsed;

    private bool IsChecked(string id) => _checks.TryGetValue(id, out var check) &&
                                         check.IsChecked == true;

    private HashSet<string> Selected() => _checks
        .Where(pair => pair.Value.IsChecked == true)
        .Select(pair => pair.Key)
        .ToHashSet(StringComparer.Ordinal);

    private void SaveFields()
    {
        var settings = AppServices.Instance.Settings;
        settings.SyncRemoteUrl = RemoteUrlBox.Text.Trim();
        settings.SyncUsername = UserBox.Text;
        settings.SyncPassword = PasswordBox.Password;
        settings.SyncPassphrase = PassphraseBox.Password;
        settings.SyncCategories = Categories.Select(c => c.Id).Where(IsChecked).ToList();
        settings.SyncIncludeCredentials = CredentialsCheck.IsChecked == true;
        settings.Save();
    }

    private void RefreshScrapeStats()
    {
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
        var raw = MediaCore.ScrapeSync(JsonSerializer.Serialize(new { op = "stats", dataDir = dir }));
        try
        {
            var root = JsonNode.Parse(raw);
            var data = root?["data"];
            var items = data?["items"]?.GetValue<int>() ?? 0;
            var bytes = (data?["posterBytes"]?.GetValue<long>() ?? 0)
                        + (data?["nfoBytes"]?.GetValue<long>() ?? 0);
            ScrapeSizeText.Text = IsChecked("scrapes")
                ? $"刮削缓存：{items} 条 · {FormatBytes(bytes)}"
                : "";
        }
        catch (Exception)
        {
            ScrapeSizeText.Text = "";
        }
    }

    private static string FormatBytes(long bytes) => bytes switch
    {
        >= 1024 * 1024 => $"{bytes / 1024.0 / 1024.0:0.0} MB",
        >= 1024 => $"{bytes / 1024.0:0} KB",
        _ => $"{bytes} B",
    };

    private async void OnTestClick(object sender, RoutedEventArgs e)
    {
        SaveFields();
        var payload = RemotePayload();
        StatusText.Text = "正在测试…";
        var result = await Task.Run(() => MediaCore.SyncCall("test", payload));
        ShowEnvelope(result, "连接正常");
    }

    private async void OnSyncClick(object sender, RoutedEventArgs e)
    {
        SaveFields();
        var settings = AppServices.Instance.Settings;
        if (string.IsNullOrWhiteSpace(settings.SyncRemoteUrl) ||
            (settings.SyncPassphrase ?? "").Length < 8)
        {
            StatusText.Text = "请填写 WebDAV 地址和至少 8 位的同步口令";
            return;
        }
        var selected = Selected();
        if (selected.Count == 0)
        {
            StatusText.Text = "至少勾选一项要同步的数据";
            return;
        }

        SyncButton.IsEnabled = false;
        StatusText.Text = "正在同步…";
        try
        {
            var payload = BuildPayload(settings, selected);
            var raw = await Task.Run(() => MediaCore.SyncCall("sync", payload));
            var root = JsonNode.Parse(raw);
            if (root?["ok"]?.GetValue<bool>() != true)
            {
                StatusText.Text = "同步失败：" + (root?["error"]?.GetValue<string>() ?? "未知错误");
                return;
            }
            var data = root["data"];
            ApplyPackage(data?["package"], settings, selected);
            settings.Save();
            var packageId = data?["packageId"]?.GetValue<string>();
            if (data?["pending"]?.GetValue<bool>() == true && !string.IsNullOrEmpty(packageId))
            {
                var dataDir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
                var commitRaw = await Task.Run(() => MediaCore.SyncCall("commit",
                    JsonSerializer.Serialize(new { dataDir, packageId })));
                var commit = JsonNode.Parse(commitRaw);
                if (commit?["ok"]?.GetValue<bool>() != true)
                {
                    StatusText.Text = "已应用，基线提交失败：" +
                                      (commit?["error"]?.GetValue<string>() ?? "未知错误");
                    return;
                }
            }
            if (selected.Contains("servers") || selected.Contains("strm"))
            {
                await AppServices.Instance.ConnectAllAsync();
            }
            RefreshScrapeStats();
            var status = data?["status"]?.GetValue<string>() ?? "done";
            var conflicts = data?["conflicts"] is JsonArray array ? array.Count : 0;
            StatusText.Text = conflicts > 0 ? $"{status} · {conflicts} 个冲突" : status;
        }
        catch (Exception ex)
        {
            StatusText.Text = "同步失败：" + ex.Message;
        }
        finally
        {
            SyncButton.IsEnabled = true;
        }
    }

    private void ShowEnvelope(string raw, string okText)
    {
        try
        {
            var root = JsonNode.Parse(raw);
            StatusText.Text = root?["ok"]?.GetValue<bool>() == true
                ? okText
                : "失败：" + (root?["error"]?.GetValue<string>() ?? "未知错误");
        }
        catch (Exception)
        {
            StatusText.Text = "失败：核心返回不是 JSON";
        }
    }

    private string RemotePayload()
    {
        var settings = AppServices.Instance.Settings;
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
        return JsonSerializer.Serialize(new
        {
            dataDir = dir,
            remote = new
            {
                baseUrl = settings.SyncRemoteUrl ?? "",
                username = settings.SyncUsername ?? "",
                password = settings.SyncPassword ?? "",
                allowHttp = true,
                allowSelfSigned = false,
            },
            passphrase = settings.SyncPassphrase ?? "",
        });
    }

    private string BuildPayload(AppSettings settings, HashSet<string> selected)
    {
        var sections = new JsonObject();
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
        var includeCredentials = CredentialsCheck.IsChecked == true;

        if (selected.Contains("servers"))
        {
            sections["sources"] = ListSection(settings.Sources
                .Where(source => source.Kind is not ("local" or "strm" or "p115" or "quark"))
                .Select(source => (source.Id, SourceNode(source, includeCredentials))));
        }
        if (selected.Contains("strm"))
        {
            sections["strmLibraries"] = ListSection(settings.Sources
                .Where(source => source.Kind == "strm")
                .Select(source => (source.Id, SourceNode(source, includeCredentials))));
        }
        if (selected.Contains("libraries"))
        {
            // 只导出本机源会把「对方源的条目」当成删除。把上次应用后留下的
            // 非本机源条目一起带回去，两端源集合不同也不会互相删。
            var ids = settings.Sources.Select(source => source.Id).ToList();
            ids.AddRange(settings.HomeLibraries.Keys
                .Concat(settings.LibraryCollages.Keys)
                .Distinct(StringComparer.Ordinal)
                .Where(id => !ids.Contains(id, StringComparer.Ordinal))
                .OrderBy(id => id, StringComparer.Ordinal));
            var items = new JsonArray();
            foreach (var id in ids)
            {
                var home = JsonSerializer.SerializeToNode(
                    settings.HomeLibraries.GetValueOrDefault(id) ?? new List<HomeLibraryEntry>(),
                    Json);
                var collage = JsonSerializer.SerializeToNode(settings.CollageFor(id), Json);
                items.Add(new JsonObject
                {
                    ["id"] = id,
                    ["data"] = new JsonObject { ["home"] = home, ["collage"] = collage },
                });
            }
            sections["libraries"] = new JsonObject { ["kind"] = "map", ["items"] = items };
            sections["preferences"] = ValueSection(new JsonObject
            {
                ["pageSize"] = settings.PageSize,
                ["showResolution"] = settings.ShowResolution,
            });
        }
        if (selected.Contains("player"))
        {
            sections["playback"] = ValueSection(new JsonObject
            {
                ["resumePlayback"] = settings.ResumePlayback,
                ["prefetchNextEpisode"] = settings.PrefetchNextEpisode,
                ["libraryShuffle"] = settings.LibraryShuffle,
                ["videoAspect"] = settings.VideoAspect,
            });
            sections["subtitles"] = ValueSection(new JsonObject
            {
                ["style"] = JsonSerializer.SerializeToNode(settings.EffectiveSubtitleStyle, Json),
            });
            sections["danmaku"] = ValueSection(
                JsonSerializer.SerializeToNode(settings.EffectiveDanmaku, Json) ?? new JsonObject());
        }
        if (selected.Contains("history"))
        {
            var raw = MediaCore.ProgressSync(JsonSerializer.Serialize(new { op = "export", dataDir = dir }));
            if (JsonNode.Parse(raw)?["data"] is JsonObject section) sections["history"] = section;
        }
        if (selected.Contains("scrapes"))
        {
            var raw = MediaCore.ScrapeSync(JsonSerializer.Serialize(new { op = "export", dataDir = dir }));
            if (JsonNode.Parse(raw)?["data"] is JsonObject section) sections["scrapes"] = section;
        }
        if (selected.Contains("cloudAuth"))
        {
            sections["cloudAuth"] = new JsonObject { ["kind"] = "map", ["items"] = new JsonArray() };
        }

        var enabledSections = Categories
            .Where(category => selected.Contains(category.Id))
            .SelectMany(category => category.Sections)
            .Distinct()
            .OrderBy(name => name)
            .ToArray();

        var payload = new JsonObject
        {
            ["dataDir"] = dir,
            ["remote"] = new JsonObject
            {
                ["baseUrl"] = settings.SyncRemoteUrl ?? "",
                ["username"] = settings.SyncUsername ?? "",
                ["password"] = settings.SyncPassword ?? "",
                ["allowHttp"] = true,
                ["allowSelfSigned"] = false,
            },
            ["passphrase"] = settings.SyncPassphrase ?? "",
            ["mode"] = "auto",
            ["firstSync"] = "merge",
            ["sections"] = sections,
            ["supportedKeys"] = new JsonObject
            {
                ["sources"] = new JsonArray("name", "kind", "base", "username", "password", "lines", "lineNames"),
                ["strmLibraries"] = new JsonArray("name", "kind", "base", "paths", "onlineScrape"),
                ["libraries"] = new JsonArray("home", "collage"),
                ["preferences"] = new JsonArray("pageSize", "showResolution"),
                ["playback"] = new JsonArray("resumePlayback", "prefetchNextEpisode", "libraryShuffle", "videoAspect"),
                ["subtitles"] = new JsonArray("style"),
                ["danmaku"] = new JsonArray(),
                ["history"] = new JsonArray(),
                ["scrapes"] = new JsonArray(),
                ["cloudAuth"] = new JsonArray(),
            },
            ["clocks"] = new JsonObject(),
            ["degraded"] = new JsonArray(),
            ["allowRollback"] = false,
            ["enabledSections"] = new JsonArray(enabledSections.Select(name => (JsonNode)name).ToArray()),
            ["device"] = new JsonObject
            {
                ["name"] = Environment.MachineName,
                ["platform"] = "Windows",
                ["appVersion"] = AppServices.AppVersion,
            },
        };
        return payload.ToJsonString();
    }

    private static JsonObject SourceNode(SourceConfig source, bool includeCredentials)
    {
        var node = JsonSerializer.SerializeToNode(source, Json)?.AsObject() ?? new JsonObject();
        node.Remove("dataDir");
        node.Remove("proxy");
        if (!includeCredentials) node.Remove("password");
        return node;
    }

    private static JsonObject ListSection(IEnumerable<(string Id, JsonObject Data)> items)
    {
        var array = new JsonArray();
        foreach (var (id, data) in items)
        {
            array.Add(new JsonObject { ["id"] = id, ["data"] = data });
        }
        return new JsonObject { ["kind"] = "list", ["items"] = array };
    }

    private static JsonObject ValueSection(JsonNode data) =>
        new() { ["kind"] = "value", ["data"] = data };

    private void ApplyPackage(JsonNode? package, AppSettings settings, HashSet<string> selected)
    {
        var sections = package?["sections"] as JsonObject;
        if (sections is null) return;
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";

        if (selected.Contains("servers") && sections["sources"] is JsonObject section)
        {
            var kept = settings.Sources.Where(source =>
                source.Kind is "local" or "strm" or "p115" or "quark").ToList();
            foreach (var source in DecodeSources(section, settings.Sources))
            {
                var old = settings.Sources.FirstOrDefault(item => item.Id == source.Id);
                var next = old is null ? source : source with
                {
                    DataDir = old.DataDir,
                    Proxy = old.Proxy,
                };
                kept.RemoveAll(item => item.Id == next.Id);
                kept.Add(next);
            }
            settings.Sources = kept;
        }
        if (selected.Contains("strm") && sections["strmLibraries"] is JsonObject strmSection)
        {
            var kept = settings.Sources.Where(source => source.Kind != "strm").ToList();
            foreach (var source in DecodeSources(strmSection, settings.Sources))
            {
                var old = settings.Sources.FirstOrDefault(item => item.Id == source.Id);
                var next = source with
                {
                    Kind = "strm",
                    DataDir = old?.DataDir ?? source.DataDir,
                    Proxy = old?.Proxy ?? source.Proxy,
                };
                kept.RemoveAll(item => item.Id == next.Id);
                kept.Add(next);
            }
            settings.Sources = kept;
        }
        if (selected.Contains("libraries"))
        {
            var libraries = sections["libraries"] as JsonObject;
            if (libraries?["items"] is JsonArray items)
            {
                settings.HomeLibraries = new Dictionary<string, List<HomeLibraryEntry>>();
                settings.LibraryCollages = new Dictionary<string, LibraryCollageOptions>();
                foreach (var item in items.OfType<JsonObject>())
                {
                    var id = item["id"]?.GetValue<string>();
                    if (string.IsNullOrEmpty(id)) continue;
                    var data = item["data"] as JsonObject;
                    if (data?["home"] is JsonNode home)
                    {
                        var entries = home.Deserialize<List<HomeLibraryEntry>>(Json);
                        if (entries is not null) settings.HomeLibraries[id] = entries;
                    }
                    if (data?["collage"] is JsonNode collage)
                    {
                        var options = collage.Deserialize<LibraryCollageOptions>(Json);
                        if (options is not null) settings.LibraryCollages[id] = options;
                    }
                }
            }
            if (sections["preferences"]?["data"] is JsonObject prefs)
            {
                if (prefs["pageSize"] is JsonNode pageSize)
                    settings.PageSize = pageSize.GetValue<int>();
                if (prefs["showResolution"] is JsonNode show)
                    settings.ShowResolution = show.GetValue<bool>();
            }
        }
        if (selected.Contains("player"))
        {
            if (sections["playback"]?["data"] is JsonObject playback)
            {
                if (playback["resumePlayback"] is JsonNode resume)
                    settings.ResumePlayback = resume.GetValue<bool>();
                if (playback["prefetchNextEpisode"] is JsonNode prefetch)
                    settings.PrefetchNextEpisode = prefetch.GetValue<bool>();
                if (playback["libraryShuffle"] is JsonNode shuffle)
                    settings.LibraryShuffle = shuffle.GetValue<bool>();
                settings.VideoAspect = playback["videoAspect"]?.GetValue<string>();
            }
            if (sections["subtitles"]?["data"]?["style"] is JsonNode style)
            {
                var decoded = style.Deserialize<SubtitleStyle>(Json);
                if (decoded is not null) settings.SubtitleStyle = decoded;
            }
            if (sections["danmaku"]?["data"] is JsonObject danmaku)
            {
                var decoded = danmaku.Deserialize<DanmakuSettings>(Json);
                if (decoded is not null) settings.Danmaku = decoded;
            }
        }
        if (selected.Contains("history") && sections["history"] is JsonObject history)
        {
            MediaCore.ProgressSync(JsonSerializer.Serialize(new { op = "apply", dataDir = dir, section = history }));
        }
        if (selected.Contains("scrapes") && sections["scrapes"] is JsonObject scrapes)
        {
            MediaCore.ScrapeSync(JsonSerializer.Serialize(new { op = "apply", dataDir = dir, section = scrapes }));
        }
    }

    private static IEnumerable<SourceConfig> DecodeSources(
        JsonObject section, IReadOnlyList<SourceConfig> local)
    {
        if (section["items"] is not JsonArray items) yield break;
        foreach (var item in items.OfType<JsonObject>())
        {
            if (item["deleted"]?.GetValue<bool>() == true) continue;
            if (item["data"] is not JsonObject data) continue;
            // 关闭「包含服务器登录凭据」时上传的条目没有 password 字段；
            // 应用时保留本机同 id 源的密码，避免反序列化失败或把源清空。
            if (data["password"] is null)
            {
                var id = data["id"]?.GetValue<string>();
                var copy = (JsonObject)data.DeepClone();
                copy["password"] = local.FirstOrDefault(source => source.Id == id)?.Password ?? "";
                data = copy;
            }
            var source = data.Deserialize<SourceConfig>(Json);
            if (source is not null) yield return source;
        }
    }
}
