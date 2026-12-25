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
        new("servers", "账号与媒体源", "媒体服务器、自定义源、网盘登录态、外部服务凭据、STRM 定义",
            false, new[] { "sources", "customSources", "strmLibraries", "cloudAuth", "services", "desktopServices" }, true),
        new("scrapes", "网盘媒体库与刮削", "媒体库、刮削元数据、手工匹配与 NFO",
            false, new[] { "scrapes" }, true),
        new("player", "播放体验", "播放、续播、字幕、弹幕、首页库与显示偏好",
            false, new[] { "libraries", "preferences", "playback", "subtitles", "danmaku" }, true),
        new("history", "观看记录与进度", "本地、STRM、网盘源的观看进度与继续观看",
            false, new[] { "history" }, true),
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
        SyncPasswordBox.Value = settings.SyncPassword ?? "";
        SyncPassphraseBox.Value = settings.SyncPassphrase ?? "";
        NewPassphraseBox.Value = "";
        RefreshBox.SelectedIndex = (settings.SyncRefreshMinutes ?? 5) switch { 0 => 0, 2 => 2, 1 => 3, _ => 1 };
        AllowHttpBox.IsChecked = settings.SyncAllowHttp ?? RemoteUrlBox.Text.Trim().StartsWith("http://", StringComparison.OrdinalIgnoreCase);

        _checks.Clear();
        CategoryPanel.Children.Clear();
        var selected = settings.SyncCategories?.ToHashSet(StringComparer.Ordinal)
                       ?? Categories.Where(c => c.DefaultOn).Select(c => c.Id).ToHashSet();
        if (selected.Any(id => Categories.All(category => category.Id != id)))
        {
            var known = selected;
            selected = new HashSet<string>(StringComparer.Ordinal);
            if (known.Contains("servers") || known.Contains("strm") || known.Contains("cloudAuth"))
                selected.Add("servers");
            if (known.Contains("scrapes")) selected.Add("scrapes");
            if (known.Contains("player") || known.Contains("libraries")) selected.Add("player");
            if (known.Contains("history")) selected.Add("history");
            if (selected.Count == 0)
                selected = Categories.Where(c => c.DefaultOn).Select(c => c.Id).ToHashSet();
        }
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
            _checks[category.Id] = check;
            CategoryPanel.Children.Add(check);
        }
        RefreshScrapeStats();
    }

    private bool IsChecked(string id) => _checks.TryGetValue(id, out var check) &&
                                         check.IsChecked == true;

    internal static bool IncludesCloudAuth(HashSet<string> selected) =>
        Categories.Any(category => selected.Contains(category.Id) && category.Sections.Contains("cloudAuth"));

    private HashSet<string> Selected() => _checks
        .Where(pair => pair.Value.IsChecked == true)
        .Select(pair => pair.Key)
        .ToHashSet(StringComparer.Ordinal);

    private bool SaveFields()
    {
        var settings = AppServices.Instance.Settings;
        settings.SyncRemoteUrl = RemoteUrlBox.Text.Trim();
        settings.SyncUsername = UserBox.Text;
        settings.SyncPassword = SyncPasswordBox.Value;
        settings.SyncPassphrase = SyncPassphraseBox.Value;
        settings.SyncCategories = Categories.Select(c => c.Id).Where(IsChecked).ToList();
        settings.SyncAllowHttp = AllowHttpBox.IsChecked == true;
        settings.SyncRefreshMinutes = RefreshBox.SelectedIndex switch { 0 => 0, 2 => 2, 3 => 1, _ => 5 };
        if (!settings.Save())
        {
            StatusText.Text = "保存失败：" +
                              (string.IsNullOrEmpty(settings.LastSaveError)
                                  ? "无法写入本机设置"
                                  : settings.LastSaveError);
            return false;
        }
        return true;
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

    private static bool AllowHttp(AppSettings settings) =>
        settings.SyncAllowHttp ?? (settings.SyncRemoteUrl ?? "").StartsWith("http://", StringComparison.OrdinalIgnoreCase);

    private static string FormatBytes(long bytes) => bytes switch
    {
        >= 1024 * 1024 => $"{bytes / 1024.0 / 1024.0:0.0} MB",
        >= 1024 => $"{bytes / 1024.0:0} KB",
        _ => $"{bytes} B",
    };

    private async void OnTestClick(object sender, RoutedEventArgs e)
    {
        if (!SaveFields()) return;
        var payload = RemotePayload();
        StatusText.Text = "正在测试…";
        var result = await Task.Run(() => MediaCore.SyncCall("test", payload));
        ShowEnvelope(result, "连接正常");
    }

    private async void OnPassphraseClick(object sender, RoutedEventArgs e)
    {
        if (!SaveFields()) return;
        var settings = AppServices.Instance.Settings;
        var oldPass = SyncPassphraseBox.Value;
        var newPass = NewPassphraseBox.Value;
        if (oldPass.Length < 8 || newPass.Length < 8)
        {
            StatusText.Text = "当前口令和新口令都至少需要 8 位";
            return;
        }
        var payload = JsonSerializer.Serialize(new
        {
            dataDir = Path.GetDirectoryName(AppSettings.FilePath) ?? "",
            remote = new
            {
                baseUrl = settings.SyncRemoteUrl ?? "",
                username = settings.SyncUsername ?? "",
                password = settings.SyncPassword ?? "",
                allowHttp = AllowHttp(settings),
                allowSelfSigned = false,
            },
            passphrase = oldPass,
            newPassphrase = newPass,
        });
        StatusText.Text = "正在更新口令…";
        var raw = await Task.Run(() => MediaCore.SyncCall("v2.passphrase.change", payload));
        try
        {
            var root = JsonNode.Parse(raw);
            if (root?["ok"]?.GetValue<bool>() != true)
            {
                StatusText.Text = "更新口令失败：" + (root?["error"]?.GetValue<string>() ?? "未知错误");
                return;
            }
            SyncPassphraseBox.Value = newPass;
            NewPassphraseBox.Value = "";
            if (!SaveFields())
            {
                StatusText.Text = "同步口令已更新，但本机保存失败；请重新填写";
                return;
            }
            StatusText.Text = "同步口令已更新；其它设备请填写新口令";
        }
        catch (Exception ex)
        {
            StatusText.Text = "更新口令失败：" + ex.Message;
        }
    }

    private async void OnSyncClick(object sender, RoutedEventArgs e)
    {
        if (!SaveFields()) return;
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
            var payload = JsonNode.Parse(BuildPayload(settings, selected))!.AsObject();
            payload["manual"] = true;
            payload["mode"] = "manual";
            var raw = await Task.Run(() => MediaCore.SyncCall("v2.sync", payload.ToJsonString()));
            var root = JsonNode.Parse(raw);
            if (root?["ok"]?.GetValue<bool>() != true)
            {
                StatusText.Text = "同步失败：" + (root?["error"]?.GetValue<string>() ?? "未知错误");
                return;
            }
            var data = root["data"];
            var applied = ApplyPackage(data?["package"], settings, selected);
            settings.Save();
            if (applied.TmdbChanged) _ = DailyService.RefreshAsync(force: true);
            var packageId = data?["packageId"]?.GetValue<string>();
            if (data?["pending"]?.GetValue<bool>() == true && !string.IsNullOrEmpty(packageId))
            {
                var dataDir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
                var commitRaw = await Task.Run(() => MediaCore.SyncCall("v2.commit",
                    JsonSerializer.Serialize(new { dataDir, packageId })));
                var commit = JsonNode.Parse(commitRaw);
                if (commit?["ok"]?.GetValue<bool>() != true)
                {
                    StatusText.Text = "已应用，基线提交失败：" +
                                      (commit?["error"]?.GetValue<string>() ?? "未知错误");
                    return;
                }
            }
            if (IncludesCloudAuth(selected) && settings.SyncCloudAuthBaselineReset != true)
            {
                settings.SyncCloudAuthBaselineReset = true;
                settings.Save();
            }
            if (selected.Contains("scrapes"))
            {
                var flushed = await SyncObjectCache.FlushAsync();
                if (flushed.Uploaded > 0 || flushed.Dropped > 0)
                {
                    StatusText.Text = flushed.Uploaded > 0
                        ? "图片对象已上传，稍后同步元数据…"
                        : "部分本地图片已失效，稍后清理远端引用…";
                    SyncAutoRunner.ScheduleLocalChange(35_000);
                }
            }
            await SyncAutoRunner.MaintainIfDueAsync(settings, selected);
            if (data?["catalogChanged"]?.GetValue<bool>() == true)
                AppServices.Instance.NotifyCatalogChanged();
            if (applied.SourcesChanged)
            {
                await AppServices.Instance.ConnectAllAsync();
            }
            if (selected.Contains("player"))
            {
                AppServices.Instance.NotifyLibraryCoversChanged();
                AppServices.Instance.NotifyHomeLibrariesChanged();
            }
            RefreshScrapeStats();
            StatusText.Text = "同步成功";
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
                allowHttp = AllowHttp(settings),
                allowSelfSigned = false,
            },
            passphrase = settings.SyncPassphrase ?? "",
        });
    }

    internal static string BuildPayload(AppSettings settings, HashSet<string> selected)
    {
        var sections = new JsonObject();
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
        var groups = selected;
        var enabledSections = Categories
            .Where(category => groups.Contains(category.Id))
            .SelectMany(category => category.Sections)
            .Distinct()
            .OrderBy(name => name)
            .ToArray();
        selected = enabledSections.ToHashSet(StringComparer.Ordinal);

        if (selected.Contains("sources"))
        {
            sections["sources"] = ListSection(settings.Sources
                .Where(source => source.Kind is not ("local" or "strm" or "p115" or "quark" or "custom"))
                .Select(source => (source.Id, SourceNode(source))));

            var customRefs = new JsonArray();
            foreach (var custom in settings.Sources.Where(source => source.Kind == "custom"))
            {
                customRefs.Add(new JsonObject
                {
                    ["id"] = custom.Id,
                    ["name"] = custom.Name,
                    ["base"] = custom.Base,
                });
            }
            var exportResponse = MediaCore.CustomCall("exportCustomSources", new JsonObject
            {
                ["dataDir"] = dir,
                ["sources"] = customRefs,
            }, null);
            if (!exportResponse.Ok || exportResponse.Data.ValueKind == JsonValueKind.Undefined)
            {
                throw new InvalidOperationException(exportResponse.Error ?? "读取本机自定义源失败");
            }
            var exported = JsonNode.Parse(exportResponse.Data.GetRawText());
            if (exported?["skipped"] is JsonArray skippedCustom && skippedCustom.Count > 0)
            {
                throw new InvalidOperationException("部分自定义源内容包缺失或损坏，已暂停同步");
            }
            if (exported?["items"] is not JsonArray customItems)
            {
                throw new InvalidOperationException("核心没有返回自定义源同步数据");
            }
            sections["customSources"] = new JsonObject
            {
                ["kind"] = "list",
                ["items"] = customItems.DeepClone(),
            };
        }
        if (selected.Contains("strmLibraries"))
        {
            sections["strmLibraries"] = ListSection(settings.Sources
                .Where(source => source.Kind == "strm")
                .Select(source => (source.Id, SourceNode(source))));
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
                ["scrapePreferences"] = JsonSerializer.SerializeToNode(settings.ScrapePreferences, Json),
            });
        }
        if (selected.Contains("playback"))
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
            // JsonNode 已挂在解析结果根节点下，不能直接挂到 sections；先断开父节点。
            if (JsonNode.Parse(raw)?["data"] is JsonObject section) sections["history"] = section.DeepClone();
        }
        if (selected.Contains("scrapes"))
        {
            var raw = MediaCore.ScrapeSync(JsonSerializer.Serialize(new { op = "export", dataDir = dir }));
            if (JsonNode.Parse(raw)?["data"] is JsonObject section) sections["scrapes"] = section.DeepClone();
        }
        if (selected.Contains("cloudAuth"))
        {
            var items = new JsonArray();
            foreach (var source in settings.Sources.Where(source => source.Kind is "p115" or "quark"))
            {
                var node = SourceNode(source);
                if (string.IsNullOrEmpty(source.Credential)) node.Remove("credential");
                items.Add(new JsonObject { ["id"] = source.Id, ["data"] = node });
            }
            sections["cloudAuth"] = new JsonObject { ["kind"] = "map", ["items"] = items };
        }
        if (selected.Contains("services"))
        {
            sections["services"] = ValueSection(new JsonObject
            {
                ["tmdbApiKey"] = TextNode(settings.TmdbApiKey),
                ["tmdbProxy"] = TextNode(settings.TmdbProxy),
                ["moviePilotUrl"] = TextNode(settings.MoviePilotUrl),
                ["moviePilotToken"] = TextNode(settings.MoviePilotToken),
            });
        }
        if (selected.Contains("desktopServices"))
        {
            sections["desktopServices"] = ValueSection(new JsonObject
            {
                ["openSubtitlesApiKey"] = TextNode(settings.OpenSubtitlesApiKey),
                ["openSubtitlesUsername"] = TextNode(settings.OpenSubtitlesUsername),
                ["openSubtitlesPassword"] = TextNode(settings.OpenSubtitlesPassword),
                ["traktEnabled"] = settings.TraktEnabled is bool enabled ? JsonValue.Create(enabled) : null,
                ["traktClientId"] = TextNode(settings.TraktClientId),
                ["traktClientSecret"] = TextNode(settings.TraktClientSecret),
                ["traktAccessToken"] = TextNode(settings.TraktAccessToken),
                ["traktRefreshToken"] = TextNode(settings.TraktRefreshToken),
                ["traktExpiresAt"] = settings.TraktExpiresAt is long expires ? JsonValue.Create(expires) : null,
                ["traktUsername"] = TextNode(settings.TraktUsername),
                ["githubProxy"] = settings.GithubProxy is null ? null : JsonValue.Create(settings.GithubProxy),
                ["subtitleLanguages"] = TextNode(settings.SubtitleLanguages),
            });
        }

        var payload = new JsonObject
        {
            ["dataDir"] = dir,
            ["remote"] = new JsonObject
            {
                ["baseUrl"] = settings.SyncRemoteUrl ?? "",
                ["username"] = settings.SyncUsername ?? "",
                ["password"] = settings.SyncPassword ?? "",
                ["allowHttp"] = AllowHttp(settings),
                ["allowSelfSigned"] = false,
            },
            ["passphrase"] = settings.SyncPassphrase ?? "",
            ["mode"] = "auto",
            ["firstSync"] = "merge",
            ["sections"] = sections,
            ["supportedKeys"] = new JsonObject
            {
                ["sources"] = new JsonArray("name", "kind", "base", "username", "password", "lines", "lineNames"),
                ["customSources"] = new JsonArray("name", "assetId", "manifest", "packageBase64", "state"),
                ["strmLibraries"] = new JsonArray("name", "kind", "base", "paths", "onlineScrape"),
                ["libraries"] = new JsonArray("home", "collage"),
                ["preferences"] = new JsonArray("pageSize", "showResolution", "scrapePreferences"),
                ["playback"] = new JsonArray("resumePlayback", "prefetchNextEpisode", "libraryShuffle", "videoAspect"),
                ["subtitles"] = new JsonArray("style"),
                ["danmaku"] = new JsonArray(),
                ["history"] = new JsonArray(),
                ["scrapes"] = new JsonArray(),
                ["cloudAuth"] = new JsonArray(),
                ["services"] = new JsonArray("tmdbApiKey", "tmdbProxy", "moviePilotUrl", "moviePilotToken"),
                ["desktopServices"] = new JsonArray(
                    "openSubtitlesApiKey", "openSubtitlesUsername", "openSubtitlesPassword",
                    "traktEnabled", "traktClientId", "traktClientSecret",
                    "traktAccessToken", "traktRefreshToken", "traktExpiresAt", "traktUsername",
                    "githubProxy", "subtitleLanguages"),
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
        if (selected.Contains("cloudAuth") && settings.SyncCloudAuthBaselineReset != true)
        {
            payload["resetSections"] = new JsonArray("cloudAuth");
        }
        return payload.ToJsonString();
    }

    private static JsonObject SourceNode(SourceConfig source)
    {
        var node = JsonSerializer.SerializeToNode(source, Json)?.AsObject() ?? new JsonObject();
        node.Remove("dataDir");
        node.Remove("proxy");
        if (source.Kind == "custom")
        {
            // 普通 sources 分区剥离本机路径；自定义源正文/资产走独立的 customSources 分区。
            node.Remove("credential");
            node.Remove("account");
        }
        return node;
    }

    private static JsonNode? TextNode(string? value) =>
        string.IsNullOrWhiteSpace(value) ? null : JsonValue.Create(value.Trim());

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

    internal readonly record struct ApplyResult(bool TmdbChanged, bool SourcesChanged);

    internal static ApplyResult ApplyPackage(JsonNode? package, AppSettings settings, HashSet<string> selected)
    {
        var tmdbChanged = false;
        var sourcesChanged = false;
        var sections = package?["sections"] as JsonObject;
        if (sections is null) return new ApplyResult(false, false);
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
        selected = Categories.Where(category => selected.Contains(category.Id))
            .SelectMany(category => category.Sections)
            .ToHashSet(StringComparer.Ordinal);
        static string? CleanText(JsonNode? node, bool trim = true)
        {
            if (node is not JsonValue value || !value.TryGetValue<string>(out var text)) return null;
            var cleaned = trim ? text.Trim() : text;
            return cleaned.Length == 0 ? null : cleaned;
        }

        if (selected.Contains("sources") && sections["sources"] is JsonObject section)
        {
            var remote = DecodeSources(section, settings.Sources)
                .Where(source => source.Kind is not ("local" or "strm" or "p115" or "quark" or "custom"))
                .GroupBy(source => source.Id, StringComparer.Ordinal)
                .ToDictionary(group => group.Key, group => group.Last(), StringComparer.Ordinal);
            var existingIds = settings.Sources.Select(source => source.Id).ToHashSet(StringComparer.Ordinal);
            var next = new List<SourceConfig>();
            foreach (var local in settings.Sources)
            {
                if (local.Kind is "local" or "strm" or "p115" or "quark" or "custom")
                {
                    next.Add(local);
                }
                else if (remote.TryGetValue(local.Id, out var source))
                {
                    next.Add(source with { DataDir = local.DataDir, Proxy = local.Proxy });
                }
            }
            foreach (var source in remote.Values.Where(source => !existingIds.Contains(source.Id)))
            {
                next.Add(source with { DataDir = dir });
            }
            if (!next.SequenceEqual(settings.Sources))
            {
                settings.Sources = next;
                sourcesChanged = true;
            }
        }
        if (selected.Contains("customSources") &&
            sections["customSources"] is JsonObject customSection &&
            customSection["items"] is JsonArray customItems)
        {
            var itemsToApply = customItems.DeepClone();
            var localCustom = settings.Sources.Where(source => source.Kind == "custom").ToList();
            var localIds = new JsonArray();
            foreach (var source in localCustom) localIds.Add(source.Id);
            var applyResponse = MediaCore.CustomCall("applyCustomSources", new JsonObject
            {
                ["dataDir"] = dir,
                ["localIds"] = localIds,
                ["items"] = itemsToApply,
                ["strict"] = true,
            }, null);
            if (!applyResponse.Ok || applyResponse.Data.ValueKind == JsonValueKind.Undefined)
            {
                throw new InvalidOperationException(applyResponse.Error ?? "应用自定义源同步数据失败");
            }
            var applyNode = JsonNode.Parse(applyResponse.Data.GetRawText());
            if (applyNode?["skipped"] is JsonArray skippedCustomRows && skippedCustomRows.Count > 0)
            {
                throw new InvalidOperationException("部分自定义源同步数据校验失败，已取消本次恢复");
            }
            if (applyNode?["sources"] is JsonArray appliedItems)
            {
                var appliedById = new Dictionary<string, SourceConfig>(StringComparer.Ordinal);
                var appliedOrder = new List<string>();
                foreach (var row in appliedItems.OfType<JsonObject>())
                {
                    var id = row["id"]?.GetValue<string>();
                    var baseValue = row["base"]?.GetValue<string>();
                    if (string.IsNullOrWhiteSpace(id) || string.IsNullOrWhiteSpace(baseValue)) continue;
                    var incomingName = (row["name"]?.GetValue<string>() ?? "").Trim();
                    var old = settings.Sources.FirstOrDefault(source =>
                        source.Id == id && source.Kind == "custom");
                    var updated = old is null
                        ? new SourceConfig(id, incomingName.Length == 0 ? "自定义源" : incomingName,
                            "custom", baseValue, "", "", DataDir: dir)
                        : old with
                        {
                            Name = incomingName.Length == 0 ? old.Name : incomingName,
                            Kind = "custom",
                            Base = baseValue,
                            DataDir = string.IsNullOrEmpty(old.DataDir) ? dir : old.DataDir,
                        };
                    appliedById[id] = updated;
                    appliedOrder.Add(id);
                }
                var skippedIds = new HashSet<string>(StringComparer.Ordinal);
                if (applyNode?["skipped"] is JsonArray skippedRows)
                {
                    foreach (var row in skippedRows.OfType<JsonObject>())
                    {
                        var id = row["id"]?.GetValue<string>();
                        if (!string.IsNullOrEmpty(id)) skippedIds.Add(id);
                    }
                }
                var existingIds = localCustom.Select(source => source.Id).ToHashSet(StringComparer.Ordinal);
                var next = new List<SourceConfig>();
                foreach (var local in settings.Sources)
                {
                    if (local.Kind != "custom")
                    {
                        next.Add(local);
                    }
                    else if (appliedById.TryGetValue(local.Id, out var updated))
                    {
                        next.Add(updated);
                    }
                    else if (skippedIds.Contains(local.Id))
                    {
                        next.Add(local);
                    }
                }
                foreach (var id in appliedOrder.Where(id => !existingIds.Contains(id)))
                {
                    if (appliedById.TryGetValue(id, out var added)) next.Add(added);
                }
                if (!next.SequenceEqual(settings.Sources))
                {
                    settings.Sources = next;
                    sourcesChanged = true;
                }
            }
        }
        if (selected.Contains("cloudAuth") && sections["cloudAuth"] is JsonObject cloudSection &&
            cloudSection["items"] is JsonArray cloudItems)
        {
            var byId = new Dictionary<string, SourceConfig>(StringComparer.Ordinal);
            var order = new List<string>();
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var item in cloudItems.OfType<JsonObject>())
            {
                var id = item["id"]?.GetValue<string>();
                if (string.IsNullOrEmpty(id)) continue;
                if (item["deleted"]?.GetValue<bool>() == true) continue;
                if (seen.Add(id)) order.Add(id);
                if (item["data"] is not JsonObject raw) continue;
                var credential = raw["credential"]?.GetValue<string>();
                var node = raw.DeepClone().AsObject();
                node.Remove("credential");
                var source = node.Deserialize<SourceConfig>(Json);
                if (source is null || source.Kind is not ("p115" or "quark")) continue;
                var old = settings.Sources.FirstOrDefault(existing => existing.Id == source.Id);
                var next = source with
                {
                    DataDir = old?.DataDir ?? dir,
                    Proxy = old?.Proxy ?? source.Proxy,
                    Credential = !string.IsNullOrEmpty(credential) ? credential : old?.Credential,
                };
                byId[id] = next;
            }
            var existingIds = settings.Sources
                .Where(source => source.Kind is "p115" or "quark")
                .Select(source => source.Id)
                .ToHashSet(StringComparer.Ordinal);
            var nextSources = new List<SourceConfig>();
            foreach (var local in settings.Sources)
            {
                if (local.Kind is "p115" or "quark")
                {
                    if (byId.TryGetValue(local.Id, out var updated)) nextSources.Add(updated);
                    else if (seen.Contains(local.Id)) nextSources.Add(local);
                }
                else nextSources.Add(local);
            }
            foreach (var id in order.Where(id => !existingIds.Contains(id)))
            {
                if (byId.TryGetValue(id, out var added)) nextSources.Add(added);
            }
            if (!nextSources.SequenceEqual(settings.Sources))
            {
                settings.Sources = nextSources;
                sourcesChanged = true;
            }
        }
        if (selected.Contains("strmLibraries") && sections["strmLibraries"] is JsonObject strmSection)
        {
            var remote = DecodeSources(strmSection, settings.Sources)
                .Where(source => source.Kind == "strm")
                .GroupBy(source => source.Id, StringComparer.Ordinal)
                .ToDictionary(group => group.Key, group => group.Last(), StringComparer.Ordinal);
            var existingIds = settings.Sources
                .Where(source => source.Kind == "strm")
                .Select(source => source.Id)
                .ToHashSet(StringComparer.Ordinal);
            var next = new List<SourceConfig>();
            foreach (var local in settings.Sources)
            {
                if (local.Kind == "strm")
                {
                    if (remote.TryGetValue(local.Id, out var source))
                    {
                        next.Add(source with
                        {
                            Kind = "strm",
                            DataDir = local.DataDir,
                            Proxy = local.Proxy,
                        });
                    }
                }
                else next.Add(local);
            }
            foreach (var source in remote.Values.Where(source => !existingIds.Contains(source.Id)))
            {
                next.Add(source with { Kind = "strm", DataDir = dir });
            }
            if (!next.SequenceEqual(settings.Sources))
            {
                settings.Sources = next;
                sourcesChanged = true;
            }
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
                if (prefs["scrapePreferences"] is JsonObject scrape)
                    settings.ScrapePreferences = scrape.Deserialize<Dictionary<string, JsonElement>>(Json) ?? new();
            }
        }
        if (selected.Contains("playback"))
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
        if (selected.Contains("services") && sections["services"]?["data"] is JsonObject serviceData)
        {
            if (serviceData.ContainsKey("tmdbApiKey"))
            {
                var next = CleanText(serviceData["tmdbApiKey"]);
                if (!string.Equals(settings.TmdbApiKey, next, StringComparison.Ordinal))
                {
                    settings.TmdbApiKey = next;
                    tmdbChanged = true;
                }
            }
            if (serviceData.ContainsKey("tmdbProxy"))
            {
                var next = CleanText(serviceData["tmdbProxy"]);
                if (!string.Equals(settings.TmdbProxy, next, StringComparison.Ordinal))
                {
                    settings.TmdbProxy = next;
                    tmdbChanged = true;
                }
            }
            if (serviceData.ContainsKey("moviePilotUrl"))
                settings.MoviePilotUrl = CleanText(serviceData["moviePilotUrl"]);
            if (serviceData.ContainsKey("moviePilotToken"))
                settings.MoviePilotToken = CleanText(serviceData["moviePilotToken"]);
        }
        if (selected.Contains("desktopServices") && sections["desktopServices"]?["data"] is JsonObject desktopData)
        {
            if (desktopData.ContainsKey("openSubtitlesApiKey"))
                settings.OpenSubtitlesApiKey = CleanText(desktopData["openSubtitlesApiKey"]);
            if (desktopData.ContainsKey("openSubtitlesUsername"))
                settings.OpenSubtitlesUsername = CleanText(desktopData["openSubtitlesUsername"]);
            if (desktopData.ContainsKey("openSubtitlesPassword"))
                settings.OpenSubtitlesPassword = CleanText(desktopData["openSubtitlesPassword"]);
            if (desktopData.ContainsKey("traktClientId"))
                settings.TraktClientId = CleanText(desktopData["traktClientId"]);
            if (desktopData.ContainsKey("traktClientSecret"))
                settings.TraktClientSecret = CleanText(desktopData["traktClientSecret"]);
            if (desktopData.ContainsKey("traktEnabled"))
            {
                settings.TraktEnabled = desktopData["traktEnabled"] is JsonValue enabledValue &&
                    enabledValue.TryGetValue<bool>(out var enabled) ? enabled : null;
            }
            if (desktopData.ContainsKey("githubProxy"))
            {
                settings.GithubProxy = desktopData["githubProxy"] is JsonValue proxyValue &&
                    proxyValue.TryGetValue<string>(out var proxy) ? proxy : null;
            }
            if (desktopData.ContainsKey("subtitleLanguages"))
                settings.SubtitleLanguages = CleanText(desktopData["subtitleLanguages"]);
            if (desktopData.ContainsKey("traktAccessToken") || desktopData.ContainsKey("traktRefreshToken"))
            {
                var access = CleanText(desktopData["traktAccessToken"]);
                var refresh = CleanText(desktopData["traktRefreshToken"]);
                if (access is null || refresh is null)
                {
                    settings.TraktAccessToken = null;
                    settings.TraktRefreshToken = null;
                    settings.TraktExpiresAt = null;
                    settings.TraktUsername = null;
                }
                else if (desktopData["traktExpiresAt"] is JsonValue expiresValue &&
                         expiresValue.TryGetValue<long>(out var expires))
                {
                    settings.TraktAccessToken = access;
                    settings.TraktRefreshToken = refresh;
                    settings.TraktExpiresAt = expires;
                    settings.TraktUsername = CleanText(desktopData["traktUsername"]);
                }
                // 凭据缺少过期时间时保持本机旧 token 不动，与 macOS 对齐，避免写入半份状态。
            }
        }
        return new ApplyResult(tmdbChanged, sourcesChanged);
    }

    private static IEnumerable<SourceConfig> DecodeSources(
        JsonObject section, IReadOnlyList<SourceConfig> local)
    {
        if (section["items"] is not JsonArray items) yield break;
        foreach (var item in items.OfType<JsonObject>())
        {
            if (item["deleted"]?.GetValue<bool>() == true) continue;
            if (item["data"] is not JsonObject data) continue;
            // 远端缺 password 字段时保留本机同 id 源的密码，避免反序列化失败或把源清空。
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
