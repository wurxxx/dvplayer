using System.Globalization;
using System.IO;
using System.Text.Json;

namespace DvPlayer.Services;

/// <summary>解析自定义源 FFI 返回 JSON 的容错读取工具；字段缺失一律给安全默认值。</summary>
internal static class CustomJson
{
    public static string Str(JsonElement e, string name, string fallback = "")
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value))
        {
            return fallback;
        }

        return value.ValueKind switch
        {
            JsonValueKind.String => value.GetString() ?? fallback,
            JsonValueKind.Number => value.GetRawText(),
            JsonValueKind.True => "true",
            JsonValueKind.False => "false",
            _ => fallback,
        };
    }

    public static string? StrOrNull(JsonElement e, string name)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value) ||
            value.ValueKind != JsonValueKind.String)
        {
            return null;
        }

        return value.GetString();
    }

    public static bool Bool(JsonElement e, string name)
    {
        return e.ValueKind == JsonValueKind.Object &&
               e.TryGetProperty(name, out var value) &&
               value.ValueKind == JsonValueKind.True;
    }

    public static int Int(JsonElement e, string name, int fallback = 0)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value))
        {
            return fallback;
        }

        if (value.ValueKind == JsonValueKind.Number && value.TryGetInt32(out var number))
        {
            return number;
        }

        if (value.ValueKind == JsonValueKind.String &&
            int.TryParse(value.GetString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out number))
        {
            return number;
        }

        return fallback;
    }

    public static long Long(JsonElement e, string name, long fallback = 0)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value))
        {
            return fallback;
        }

        if (value.ValueKind == JsonValueKind.Number && value.TryGetInt64(out var number))
        {
            return number;
        }

        return fallback;
    }

    public static double? DoubleOrNull(JsonElement e, string name)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value) ||
            value.ValueKind != JsonValueKind.Number || !value.TryGetDouble(out var number))
        {
            return null;
        }

        return number;
    }

    public static int? IntOrNull(JsonElement e, string name)
    {
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value) ||
            value.ValueKind != JsonValueKind.Number || !value.TryGetInt32(out var number))
        {
            return null;
        }

        return number;
    }

    public static List<string> StringList(JsonElement e, string name)
    {
        var list = new List<string>();
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty(name, out var value) ||
            value.ValueKind != JsonValueKind.Array)
        {
            return list;
        }

        foreach (var item in value.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.String)
            {
                list.Add(item.GetString() ?? string.Empty);
            }
        }

        return list;
    }

    public static JsonElement NullElement() => JsonSerializer.SerializeToElement<object?>(null);
}

internal sealed record CustomResult<T>(
    bool Ok,
    T? Data,
    string? Error,
    string? ErrorCode,
    string? Code)
{
    public static CustomResult<T> Success(T data) => new(true, data, null, null, null);

    public static CustomResult<T> Fail(string error, string? errorCode = null, string? code = null) =>
        new(false, default, error, errorCode, code);

    public string ErrorMessage => Error ?? "未知错误";

    public bool IsKeyError => CustomSourceClient.IsKeyFailure(ErrorCode, Error);

    public bool IsHttpConfirmError => CustomSourceClient.IsHttpConfirmFailure(ErrorCode, Error);

    public bool IsConfirmRequiredError => CustomSourceClient.IsConfirmRequiredFailure(ErrorCode, Error);

    public bool IsInteractionRequired => ErrorCode == "INTERACTION_REQUIRED";
}

internal sealed record CustomPermissions(
    IReadOnlyList<string> Domains,
    IReadOnlyList<string> Capabilities,
    IReadOnlyList<string> Unsupported,
    bool Http,
    IReadOnlyList<string> MediaDomains,
    IReadOnlyList<string> ImageDomains,
    IReadOnlyList<string> OptionalCapabilities,
    IReadOnlyList<string> RequiredUnsupported);

internal sealed record CustomFieldOption(string Label, JsonElement Value, bool Home);

internal sealed record CustomSettingField(
    string Key,
    string Label,
    string Kind,
    bool Required,
    JsonElement Default,
    string Help,
    double? Min,
    double? Max,
    double? Step,
    IReadOnlyList<CustomFieldOption> Options);

internal sealed record CustomWarehouse(int Index, string Name, string Host);

internal sealed record CustomTvBoxSite(
    int Index,
    string Key,
    string Name,
    int Type,
    string Api,
    string ExtKind,
    string Status,
    string Reason,
    bool Searchable,
    bool QuickSearch,
    bool Filterable,
    bool Http);

internal sealed record CustomTvBoxLive(
    int Index,
    string Name,
    int Type,
    string Status,
    string Reason,
    bool Http,
    string UrlHost,
    bool HasUa);

internal sealed record CustomTvBoxCounts(
    int Sites,
    int SupportedSites,
    int UnsupportedSites,
    int Lives,
    int Parses);

internal sealed record CustomTvBox(
    CustomTvBoxCounts Counts,
    IReadOnlyList<CustomWarehouse> Warehouses,
    IReadOnlyList<CustomTvBoxSite> Sites,
    IReadOnlyList<CustomTvBoxLive> Lives,
    bool SpiderPresent,
    bool SpiderDeclaredMd5);

internal sealed record CustomPlaylist(
    int ChannelCount,
    IReadOnlyList<string> Groups,
    int TvgUrls,
    bool LocalFileOnly);

internal sealed record CustomDuplicateAsset(string AssetId, string DisplayName);

internal sealed record CustomManifest(
    string AssetId,
    string Format,
    string DisplayName,
    string Version,
    string Author,
    string DefinitionId,
    string Api,
    IReadOnlyList<string> Requires,
    bool AllowHttpDeclared,
    CustomPermissions Permissions,
    string Fingerprint,
    bool Encrypted,
    bool SignaturePresent,
    string Trust,
    IReadOnlyList<CustomSettingField> SettingsFields,
    IReadOnlyList<string> AllowedHosts,
    long FetchedAtMs,
    string? Etag,
    string? LastModified,
    string StagingId,
    string InputName,
    bool NeedsKey,
    string ResponseType,
    bool CanConfirm,
    bool Locked,
    bool RequiresWarehouseSelection,
    CustomTvBox? TvBox,
    CustomPlaylist? Playlist,
    IReadOnlyList<CustomDuplicateAsset> Duplicates,
    long? Size,
    IReadOnlyList<string> WarehouseParent,
    string? IconPng,
    int Schema,
    int Revision,
    IReadOnlyList<string> Features,
    int ContainerVersion)
{
    public bool IsEncryptedPlaceholder => Locked || (Format == "encrypted" && string.IsNullOrEmpty(StagingId));
}

internal sealed record CustomLiveAdded(string Id, string Name, string UrlHost);

internal sealed record CustomLiveSkipped(string Name, string UrlHost, string Reason);

internal sealed record CustomLiveError(string Name, string Error);

internal sealed record CustomLiveImport(
    IReadOnlyList<CustomLiveAdded> Added,
    IReadOnlyList<CustomLiveSkipped> Skipped,
    IReadOnlyList<CustomLiveError> Errors);

internal sealed record CustomProbeSite(string Key, string Name, bool Ok, string? Error);

internal sealed record CustomProbeLive(
    int Index,
    string Name,
    bool Ok,
    int? ChannelCount,
    IReadOnlyList<string> Groups,
    string? Error);

internal sealed record CustomProbeScript(bool Ok, string? Error, int? ChannelCount);

internal sealed record CustomProbeResult(
    IReadOnlyList<CustomProbeSite> Sites,
    IReadOnlyList<CustomProbeLive> Lives,
    CustomProbeScript? Script);

internal sealed record CustomConfirmResult(
    SourceConfig? SourceConfig,
    CustomManifest? Manifest,
    CustomLiveImport? LiveImport,
    IReadOnlyList<CustomProbeSite> Sites,
    IReadOnlyList<CustomProbeLive> Lives,
    IReadOnlyList<string> EnabledSites,
    IReadOnlyList<string> EnabledLives,
    string? LiveName,
    int? LiveChannelCount);

internal sealed record CustomUpdateSettingsResult(CustomManifest? Manifest);

internal sealed record CustomRefreshResult(
    bool UpToDate,
    bool Updated,
    bool RequiresConfirmation,
    IReadOnlyList<string> Changes,
    IReadOnlyList<string> RemovedSites,
    string? NewFingerprint,
    CustomManifest? Manifest,
    string ResponseType);

internal sealed record CustomUpdateAssetResult(
    bool Updated,
    bool RequiresConfirmation,
    IReadOnlyList<string> Changes,
    string? NewFingerprint,
    CustomManifest? Manifest);

internal sealed record CustomUnlockResult(bool Unlocked, CustomManifest? Manifest);

internal sealed record CustomRemoveResult(bool Removed, bool AssetRemoved);

internal sealed record CustomTvBoxInstanceSite(
    string Key,
    string Name,
    int Type,
    string Status,
    string Reason,
    bool Searchable,
    bool QuickSearch,
    bool Filterable,
    bool Http);

/// <summary>
/// instanceInfo 的结果：已有实例的真实设置、启用站点 / 直播、默认站点与 HTTP 确认态。
/// 不含密钥、脚本正文或站点 API URL。
/// </summary>
internal sealed record CustomInstanceInfo(
    string AssetId,
    string InstanceId,
    CustomManifest Manifest,
    IReadOnlyDictionary<string, JsonElement> Settings,
    bool AllowHttpConfirmed,
    IReadOnlyList<string> EnabledSites,
    IReadOnlyList<int> EnabledLives,
    string? DefaultSite,
    IReadOnlyList<string> HiddenSites,
    IReadOnlyList<CustomTvBoxInstanceSite> TvBoxSites,
    IReadOnlyList<CustomTvBoxLive> TvBoxLives);

/// <summary>
/// 自定义源的平台侧调用封装：只负责把 UI 的选项拼成 payload、把 key 单独交给核心，
/// 并把响应解析成不含密钥和脚本文本的展示模型。所有调用都经 Task.Run 离开 UI 线程。
/// </summary>
internal static class CustomSourceClient
{
    /// <summary>核心格式输入上限：MAX_SOURCE_BYTES + 1024。</summary>
    public const int MaxInputBytes = 5 * 1024 * 1024 + 1024;

    /// <summary>与 SourceConfig.DataDir / 本地源进度目录一致：settings.json 所在目录。</summary>
    public static string DataDir => Path.GetDirectoryName(AppSettings.FilePath) ?? string.Empty;

    public static string? RememberedKey(SourceConfig? source) =>
        string.IsNullOrWhiteSpace(source?.Credential) ? null : source!.Credential.Trim();

    public static bool IsKeyFailure(string? errorCode, string? message)
    {
        if (errorCode is "KEY_REQUIRED" or "DECRYPT_FAILED")
        {
            return true;
        }

        if (!string.IsNullOrEmpty(errorCode) || string.IsNullOrEmpty(message))
        {
            return false;
        }

        return message.Contains("导入密钥", StringComparison.Ordinal) ||
               message.Contains("密钥不正确", StringComparison.Ordinal);
    }

    public static bool IsHttpConfirmFailure(string? errorCode, string? message)
    {
        if (errorCode == "HTTP_CONFIRM_REQUIRED")
        {
            return true;
        }

        if (!string.IsNullOrEmpty(errorCode) || string.IsNullOrEmpty(message))
        {
            return false;
        }

        return message.Contains("明文 HTTP", StringComparison.Ordinal) ||
               message.Contains("确认允许", StringComparison.Ordinal);
    }

    public static bool IsConfirmRequiredFailure(string? errorCode, string? message)
    {
        if (errorCode == "CONFIRM_REQUIRED")
        {
            return true;
        }

        if (!string.IsNullOrEmpty(errorCode) || string.IsNullOrEmpty(message))
        {
            return false;
        }

        return message.Contains("重新确认授权域名", StringComparison.Ordinal) ||
               message.Contains("需要重新确认", StringComparison.Ordinal);
    }

    private static string? CleanUserAgent(string? userAgent) =>
        string.IsNullOrWhiteSpace(userAgent) ? null : userAgent.Trim();

    private static async Task<CustomResult<T>> CallAsync<T>(
        string op, object payload, string? key, Func<JsonElement, T> parse)
    {
        var response = await Task.Run(() => MediaCore.CustomCall(op, payload, key))
            .ConfigureAwait(false);
        if (!response.Ok)
        {
            return CustomResult<T>.Fail(response.Error ?? "未知错误", response.ErrorCode, response.Code);
        }

        if (response.Data.ValueKind == JsonValueKind.Undefined ||
            response.Data.ValueKind == JsonValueKind.Null)
        {
            return CustomResult<T>.Fail("共享核心没有返回数据");
        }

        try
        {
            return CustomResult<T>.Success(parse(response.Data));
        }
        catch (Exception ex) when (ex is JsonException or InvalidOperationException or FormatException
                                       or KeyNotFoundException or OverflowException)
        {
            return CustomResult<T>.Fail("共享核心返回的数据格式不正确");
        }
    }

    // —— 导入 ——

    public static async Task<CustomResult<CustomManifest>> PreviewFileAsync(
        string dataDir, string filePath, string? key, bool allowHttp, string? userAgent)
    {
        if (string.IsNullOrWhiteSpace(filePath))
        {
            return CustomResult<CustomManifest>.Fail("请先选择文件");
        }

        string? error = null;
        object? payload = null;
        try
        {
            (error, payload) = await Task.Run(() =>
            {
                var info = new FileInfo(filePath);
                if (!info.Exists)
                {
                    return ("文件不存在", (object?)null);
                }

                if (info.Length > MaxInputBytes)
                {
                    return ("输入超过 5 MiB 上限", null);
                }

                var bytes = File.ReadAllBytes(filePath);
                return ("", (object)new
                {
                    dataDir,
                    source = "file",
                    name = Path.GetFileName(filePath),
                    contentBase64 = Convert.ToBase64String(bytes),
                    allowHttp,
                    userAgent = CleanUserAgent(userAgent) ?? string.Empty,
                });
            }).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or NotSupportedException)
        {
            return CustomResult<CustomManifest>.Fail("读取文件失败：" + ex.Message);
        }

        if (!string.IsNullOrEmpty(error))
        {
            return CustomResult<CustomManifest>.Fail(error);
        }

        return await CallAsync("preview", payload!, key, ParseManifest).ConfigureAwait(false);
    }

    public static Task<CustomResult<CustomManifest>> PreviewUrlAsync(
        string dataDir, string url, string? userAgent, bool allowHttp, string? key)
    {
        var payload = new
        {
            dataDir,
            source = "url",
            url = url.Trim(),
            userAgent = CleanUserAgent(userAgent) ?? string.Empty,
            allowHttp,
        };
        return CallAsync("preview", payload, key, ParseManifest);
    }

    public static Task<CustomResult<CustomManifest>> SelectWarehouseAsync(
        string dataDir, string stagingId, int index, bool allowHttp, string? key)
    {
        var payload = new { dataDir, stagingId, index, allowHttp };
        return CallAsync("selectWarehouse", payload, key, ParseManifest);
    }

    public static Task<CustomResult<CustomProbeResult>> ProbeAsync(
        string dataDir, string stagingId, IReadOnlyList<string> selectedSites,
        IReadOnlyList<int> selectedLives, bool allowHttpConfirmed, string? key)
    {
        var payload = new
        {
            dataDir,
            stagingId,
            selectedSites,
            selectedLives,
            allowHttpConfirmed,
        };
        return CallAsync("probe", payload, key, ParseProbe);
    }

    public static Task<CustomResult<CustomConfirmResult>> ConfirmAsync(
        string dataDir, string stagingId, string? name,
        IReadOnlyDictionary<string, JsonElement> settings,
        IReadOnlyList<string> selectedSites, IReadOnlyList<int> selectedLives,
        bool allowHttpConfirmed, string? key)
    {
        var payload = new
        {
            dataDir,
            stagingId,
            name = name?.Trim() ?? string.Empty,
            settings,
            selectedSites,
            selectedLives,
            allowHttpConfirmed,
        };
        return CallAsync("confirm", payload, key, ParseConfirm);
    }

    // —— 管理 ——

    public static Task<CustomResult<IReadOnlyList<CustomManifest>>> ListAssetsAsync(string dataDir) =>
        CallAsync("listAssets", new { dataDir }, null, e =>
        {
            var array = e.ValueKind == JsonValueKind.Array
                ? e
                : e.ValueKind == JsonValueKind.Object && e.TryGetProperty("assets", out var assets) &&
                  assets.ValueKind == JsonValueKind.Array
                    ? assets
                    : throw new InvalidOperationException("listAssets must return assets");
            return (IReadOnlyList<CustomManifest>)array.EnumerateArray()
                .Where(item => item.ValueKind == JsonValueKind.Object)
                .Select(ParseManifest).ToList();
        });

    public static Task<CustomResult<CustomInstanceInfo>> InstanceInfoAsync(
        string dataDir, string instanceId, string assetId)
    {
        var payload = new { dataDir, instanceId, assetId };
        return CallAsync("instanceInfo", payload, null, ParseInstanceInfo);
    }

    public static Task<CustomResult<CustomUnlockResult>> UnlockAsync(
        string dataDir, string assetId, string key)
    {
        var payload = new { dataDir, assetId };
        return CallAsync("unlock", payload, key, e => new CustomUnlockResult(
            CustomJson.Bool(e, "unlocked"),
            e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
                ? ParseManifest(m)
                : null));
    }

    public static Task<CustomResult<CustomUnlockResult>> LockAsync(string assetId)
    {
        var payload = new { assetId };
        return CallAsync("lock", payload, null, e => new CustomUnlockResult(
            CustomJson.Bool(e, "locked"),
            e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
                ? ParseManifest(m)
                : null));
    }

    public static Task<CustomResult<CustomUpdateSettingsResult>> UpdateSettingsAsync(
        string dataDir, string assetId, string instanceId,
        IReadOnlyDictionary<string, JsonElement> settings,
        bool confirmHosts, bool? allowHttpConfirmed = null,
        IReadOnlyList<string>? enabledSites = null,
        string? defaultSite = null,
        IReadOnlyList<string>? hiddenSites = null)
    {
        var payload = new Dictionary<string, object?>
        {
            ["dataDir"] = dataDir,
            ["assetId"] = assetId,
            ["instanceId"] = instanceId,
            ["settings"] = settings,
            ["confirmHosts"] = confirmHosts,
        };
        if (allowHttpConfirmed is bool allowHttp)
        {
            payload["allowHttpConfirmed"] = allowHttp;
        }

        if (enabledSites is not null)
        {
            payload["enabledSites"] = enabledSites;
        }

        if (!string.IsNullOrWhiteSpace(defaultSite))
        {
            payload["defaultSite"] = defaultSite;
        }

        if (hiddenSites is not null)
        {
            payload["hiddenSites"] = hiddenSites;
        }

        return CallAsync("updateSettings", payload, null, e => new CustomUpdateSettingsResult(
            e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
                ? ParseManifest(m)
                : null));
    }

    public static Task<CustomResult<CustomRefreshResult>> RefreshAsync(
        string dataDir, string assetId, bool allowHttp, string? userAgent,
        bool confirmChanges, bool confirmRemovedSites, string? key)
    {
        var payload = new
        {
            dataDir,
            assetId,
            allowHttp,
            userAgent = CleanUserAgent(userAgent),
            confirmChanges,
            confirmRemovedSites,
        };
        return CallAsync("refresh", payload, key, e => new CustomRefreshResult(
            CustomJson.Bool(e, "upToDate"),
            CustomJson.Bool(e, "updated"),
            CustomJson.Bool(e, "requiresConfirmation"),
            CustomJson.StringList(e, "changes"),
            CustomJson.StringList(e, "removedSites"),
            CustomJson.StrOrNull(e, "newFingerprint"),
            e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
                ? ParseManifest(m)
                : null,
            CustomJson.Str(e, "responseType")));
    }

    public static Task<CustomResult<CustomUpdateAssetResult>> UpdateAssetAsync(
        string dataDir, string assetId, string stagingId, bool confirmChanges, string? key)
    {
        var payload = new { dataDir, assetId, stagingId, confirmChanges };
        return CallAsync("updateAsset", payload, key, e => new CustomUpdateAssetResult(
            CustomJson.Bool(e, "updated"),
            CustomJson.Bool(e, "requiresConfirmation"),
            CustomJson.StringList(e, "changes"),
            CustomJson.StrOrNull(e, "newFingerprint"),
            e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
                ? ParseManifest(m)
                : null));
    }

    public static Task<CustomResult<CustomRemoveResult>> RemoveInstanceAsync(
        string dataDir, string instanceId, string assetId)
    {
        var payload = new { dataDir, instanceId, assetId };
        return CallAsync("removeInstance", payload, null, e => new CustomRemoveResult(
            CustomJson.Bool(e, "removed"),
            CustomJson.Bool(e, "assetRemoved")));
    }

    public static void RemoveStoredSource(AppSettings settings, string sourceId)
    {
        settings.Sources.RemoveAll(source => source.Id == sourceId);
        settings.LibraryCollages.Remove(sourceId);
        settings.HomeLibraries.Remove(sourceId);
        if (settings.LastSourceId == sourceId)
        {
            settings.LastSourceId = null;
        }
    }

    // —— 响应解析 ——

    private static CustomManifest ParseManifest(JsonElement e)
    {
        var permissions = new CustomPermissions(
            Array.Empty<string>(), Array.Empty<string>(), Array.Empty<string>(), false,
            Array.Empty<string>(), Array.Empty<string>(), Array.Empty<string>(), Array.Empty<string>());
        if (e.TryGetProperty("permissions", out var p) && p.ValueKind == JsonValueKind.Object)
        {
            permissions = new CustomPermissions(
                CustomJson.StringList(p, "domains"),
                CustomJson.StringList(p, "capabilities"),
                CustomJson.StringList(p, "unsupported"),
                CustomJson.Bool(p, "http"),
                CustomJson.StringList(p, "mediaDomains"),
                CustomJson.StringList(p, "imageDomains"),
                CustomJson.StringList(p, "optionalCapabilities"),
                CustomJson.StringList(p, "requiredUnsupported"));
        }

        var fields = new List<CustomSettingField>();
        if (e.TryGetProperty("settingsFields", out var sf) && sf.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in sf.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.Object)
                {
                    continue;
                }

                var defaultElement = item.TryGetProperty("default", out var dv)
                    ? dv.Clone()
                    : CustomJson.NullElement();
                var options = new List<CustomFieldOption>();
                if (item.TryGetProperty("options", out var oa) && oa.ValueKind == JsonValueKind.Array)
                {
                    foreach (var opt in oa.EnumerateArray())
                    {
                        if (opt.ValueKind != JsonValueKind.Object)
                        {
                            continue;
                        }

                        var value = opt.TryGetProperty("value", out var ov)
                            ? ov.Clone()
                            : CustomJson.NullElement();
                        options.Add(new CustomFieldOption(
                            CustomJson.Str(opt, "label"), value, CustomJson.Bool(opt, "home")));
                    }
                }

                fields.Add(new CustomSettingField(
                    CustomJson.Str(item, "key"),
                    CustomJson.Str(item, "label"),
                    CustomJson.Str(item, "type", "text"),
                    CustomJson.Bool(item, "required"),
                    defaultElement,
                    CustomJson.Str(item, "help"),
                    CustomJson.DoubleOrNull(item, "min"),
                    CustomJson.DoubleOrNull(item, "max"),
                    CustomJson.DoubleOrNull(item, "step"),
                    options));
            }
        }

        CustomTvBox? tvbox = null;
        if (e.TryGetProperty("tvbox", out var tv) && tv.ValueKind == JsonValueKind.Object)
        {
            var counts = new CustomTvBoxCounts(0, 0, 0, 0, 0);
            if (tv.TryGetProperty("counts", out var c) && c.ValueKind == JsonValueKind.Object)
            {
                counts = new CustomTvBoxCounts(
                    CustomJson.Int(c, "sites"),
                    CustomJson.Int(c, "supportedSites"),
                    CustomJson.Int(c, "unsupportedSites"),
                    CustomJson.Int(c, "lives"),
                    CustomJson.Int(c, "parses"));
            }

            var warehouses = new List<CustomWarehouse>();
            if (tv.TryGetProperty("warehouses", out var wa) && wa.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in wa.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.Object)
                    {
                        continue;
                    }

                    warehouses.Add(new CustomWarehouse(
                        CustomJson.Int(item, "index"),
                        CustomJson.Str(item, "name"),
                        CustomJson.Str(item, "host")));
                }
            }

            var sites = new List<CustomTvBoxSite>();
            if (tv.TryGetProperty("sites", out var sa) && sa.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in sa.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.Object)
                    {
                        continue;
                    }

                    sites.Add(new CustomTvBoxSite(
                        CustomJson.Int(item, "index"),
                        CustomJson.Str(item, "key"),
                        CustomJson.Str(item, "name"),
                        CustomJson.Int(item, "type", -1),
                        CustomJson.Str(item, "api"),
                        CustomJson.Str(item, "extKind"),
                        CustomJson.Str(item, "status", "unsupported"),
                        CustomJson.Str(item, "reason"),
                        CustomJson.Bool(item, "searchable"),
                        CustomJson.Bool(item, "quickSearch"),
                        CustomJson.Bool(item, "filterable"),
                        CustomJson.Bool(item, "http")));
                }
            }

            var lives = new List<CustomTvBoxLive>();
            if (tv.TryGetProperty("lives", out var la) && la.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in la.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.Object)
                    {
                        continue;
                    }

                    lives.Add(new CustomTvBoxLive(
                        CustomJson.Int(item, "index"),
                        CustomJson.Str(item, "name"),
                        CustomJson.Int(item, "type", 0),
                        CustomJson.Str(item, "status", "unsupported"),
                        CustomJson.Str(item, "reason"),
                        CustomJson.Bool(item, "http"),
                        CustomJson.Str(item, "urlHost"),
                        CustomJson.Bool(item, "hasUa")));
                }
            }

            tvbox = new CustomTvBox(
                counts, warehouses, sites, lives,
                CustomJson.Bool(tv, "spiderPresent"),
                CustomJson.Bool(tv, "spiderDeclaredMd5"));
        }

        CustomPlaylist? playlist = null;
        if (e.TryGetProperty("playlist", out var pl) && pl.ValueKind == JsonValueKind.Object)
        {
            playlist = new CustomPlaylist(
                CustomJson.Int(pl, "channelCount"),
                CustomJson.StringList(pl, "groups"),
                CustomJson.Int(pl, "tvgUrls"),
                CustomJson.Bool(pl, "localFileOnly"));
        }

        var duplicates = new List<CustomDuplicateAsset>();
        if (e.TryGetProperty("duplicateAssets", out var da) && da.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in da.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Object)
                {
                    duplicates.Add(new CustomDuplicateAsset(
                        CustomJson.Str(item, "assetId"),
                        CustomJson.Str(item, "displayName")));
                }
            }
        }

        long? size = null;
        if (e.TryGetProperty("size", out var sz) && sz.ValueKind == JsonValueKind.Number &&
            sz.TryGetInt64(out var sizeValue))
        {
            size = sizeValue;
        }

        return new CustomManifest(
            CustomJson.Str(e, "assetId"),
            CustomJson.Str(e, "format"),
            CustomJson.Str(e, "displayName"),
            CustomJson.Str(e, "version"),
            CustomJson.Str(e, "author"),
            CustomJson.Str(e, "definitionId"),
            CustomJson.Str(e, "api"),
            CustomJson.StringList(e, "requires"),
            CustomJson.Bool(e, "allowHttpDeclared"),
            permissions,
            CustomJson.Str(e, "fingerprint"),
            CustomJson.Bool(e, "encrypted"),
            CustomJson.Bool(e, "signaturePresent"),
            CustomJson.Str(e, "trust"),
            fields,
            CustomJson.StringList(e, "allowedHosts"),
            CustomJson.Long(e, "fetchedAtMs"),
            CustomJson.StrOrNull(e, "etag"),
            CustomJson.StrOrNull(e, "lastModified"),
            CustomJson.Str(e, "stagingId"),
            CustomJson.Str(e, "inputName"),
            CustomJson.Bool(e, "needsKey"),
            CustomJson.Str(e, "responseType"),
            CustomJson.Bool(e, "canConfirm"),
            CustomJson.Bool(e, "locked"),
            CustomJson.Bool(e, "requiresWarehouseSelection"),
            tvbox,
            playlist,
            duplicates,
            size,
            CustomJson.StringList(e, "warehouseParent"),
            CustomJson.StrOrNull(e, "iconPng"),
            CustomJson.Int(e, "schema", 1),
            CustomJson.Int(e, "revision", 1),
            CustomJson.StringList(e, "features"),
            CustomJson.Int(e, "containerVersion"));
    }

    private static CustomInstanceInfo ParseInstanceInfo(JsonElement e)
    {
        var manifest = e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
            ? ParseManifest(m)
            : throw new InvalidOperationException("instanceInfo missing manifest");
        var settings = new Dictionary<string, JsonElement>(StringComparer.Ordinal);
        if (e.TryGetProperty("settings", out var map) && map.ValueKind == JsonValueKind.Object)
        {
            foreach (var property in map.EnumerateObject())
            {
                settings[property.Name] = property.Value.Clone();
            }
        }

        var enabledLives = new List<int>();
        if (e.TryGetProperty("enabledLives", out var liveArray) && liveArray.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in liveArray.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Number && item.TryGetInt32(out var index))
                {
                    enabledLives.Add(index);
                }
                else if (item.ValueKind == JsonValueKind.String &&
                         int.TryParse(item.GetString(), NumberStyles.Integer,
                             CultureInfo.InvariantCulture, out var parsed))
                {
                    enabledLives.Add(parsed);
                }
            }
        }

        var sites = new List<CustomTvBoxInstanceSite>();
        var lives = new List<CustomTvBoxLive>();
        if (e.TryGetProperty("tvbox", out var tv) && tv.ValueKind == JsonValueKind.Object)
        {
            if (tv.TryGetProperty("sites", out var siteArray) && siteArray.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in siteArray.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.Object)
                    {
                        continue;
                    }

                    sites.Add(new CustomTvBoxInstanceSite(
                        CustomJson.Str(item, "key"),
                        CustomJson.Str(item, "name"),
                        CustomJson.Int(item, "type", -1),
                        CustomJson.Str(item, "status", "unsupported"),
                        CustomJson.Str(item, "reason"),
                        CustomJson.Bool(item, "searchable"),
                        CustomJson.Bool(item, "quickSearch"),
                        CustomJson.Bool(item, "filterable"),
                        CustomJson.Bool(item, "http")));
                }
            }

            if (tv.TryGetProperty("lives", out var liveItems) && liveItems.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in liveItems.EnumerateArray())
                {
                    if (item.ValueKind != JsonValueKind.Object)
                    {
                        continue;
                    }

                    lives.Add(new CustomTvBoxLive(
                        CustomJson.Int(item, "index"),
                        CustomJson.Str(item, "name"),
                        CustomJson.Int(item, "type", 0),
                        CustomJson.Str(item, "status", "unsupported"),
                        CustomJson.Str(item, "reason"),
                        CustomJson.Bool(item, "http"),
                        CustomJson.Str(item, "urlHost"),
                        CustomJson.Bool(item, "hasUa")));
                }
            }
        }

        return new CustomInstanceInfo(
            CustomJson.Str(e, "assetId"),
            CustomJson.Str(e, "instanceId"),
            manifest,
            settings,
            CustomJson.Bool(e, "allowHttpConfirmed"),
            CustomJson.StringList(e, "enabledSites"),
            enabledLives,
            CustomJson.StrOrNull(e, "defaultSite"),
            CustomJson.StringList(e, "hiddenSites"),
            sites,
            lives);
    }

    private static List<CustomProbeSite> ParseProbeSites(JsonElement e)
    {
        var list = new List<CustomProbeSite>();
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty("sites", out var arr) ||
            arr.ValueKind != JsonValueKind.Array)
        {
            return list;
        }

        foreach (var item in arr.EnumerateArray())
        {
            if (item.ValueKind != JsonValueKind.Object)
            {
                continue;
            }

            list.Add(new CustomProbeSite(
                CustomJson.Str(item, "key"),
                CustomJson.Str(item, "name"),
                CustomJson.Bool(item, "ok"),
                CustomJson.StrOrNull(item, "error")));
        }

        return list;
    }

    private static List<CustomProbeLive> ParseProbeLives(JsonElement e)
    {
        var list = new List<CustomProbeLive>();
        if (e.ValueKind != JsonValueKind.Object || !e.TryGetProperty("lives", out var arr) ||
            arr.ValueKind != JsonValueKind.Array)
        {
            return list;
        }

        foreach (var item in arr.EnumerateArray())
        {
            if (item.ValueKind != JsonValueKind.Object)
            {
                continue;
            }

            list.Add(new CustomProbeLive(
                CustomJson.Int(item, "index"),
                CustomJson.Str(item, "name"),
                CustomJson.Bool(item, "ok"),
                CustomJson.IntOrNull(item, "channelCount"),
                CustomJson.StringList(item, "groups"),
                CustomJson.StrOrNull(item, "error")));
        }

        return list;
    }

    private static CustomProbeScript? ParseScript(JsonElement e)
    {
        if (!e.TryGetProperty("script", out var script) || script.ValueKind != JsonValueKind.Object)
        {
            return null;
        }

        return new CustomProbeScript(
            CustomJson.Bool(script, "ok"),
            CustomJson.StrOrNull(script, "error"),
            CustomJson.IntOrNull(script, "channelCount"));
    }

    private static CustomProbeResult ParseProbe(JsonElement e)
    {
        var sites = ParseProbeSites(e);
        var lives = ParseProbeLives(e);
        var script = ParseScript(e);
        return new CustomProbeResult(sites, lives, script);
    }

    private static CustomLiveImport? ParseLiveImport(JsonElement e)
    {
        if (!e.TryGetProperty("liveImport", out var liveImport) ||
            liveImport.ValueKind != JsonValueKind.Object)
        {
            return null;
        }

        var added = new List<CustomLiveAdded>();
        if (liveImport.TryGetProperty("added", out var aa) && aa.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in aa.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Object)
                {
                    added.Add(new CustomLiveAdded(
                        CustomJson.Str(item, "id"),
                        CustomJson.Str(item, "name"),
                        CustomJson.Str(item, "urlHost")));
                }
            }
        }

        var skipped = new List<CustomLiveSkipped>();
        if (liveImport.TryGetProperty("skipped", out var sa) && sa.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in sa.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Object)
                {
                    skipped.Add(new CustomLiveSkipped(
                        CustomJson.Str(item, "name"),
                        CustomJson.Str(item, "urlHost"),
                        CustomJson.Str(item, "reason")));
                }
            }
        }

        var errors = new List<CustomLiveError>();
        if (liveImport.TryGetProperty("errors", out var ea) && ea.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in ea.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Object)
                {
                    errors.Add(new CustomLiveError(
                        CustomJson.Str(item, "name"),
                        CustomJson.Str(item, "error")));
                }
            }
        }

        return new CustomLiveImport(added, skipped, errors);
    }

    private static CustomConfirmResult ParseConfirm(JsonElement e)
    {
        SourceConfig? sourceConfig = null;
        if (e.TryGetProperty("sourceConfig", out var sc) && sc.ValueKind == JsonValueKind.Object)
        {
            sourceConfig = new SourceConfig(
                CustomJson.Str(sc, "id"),
                CustomJson.Str(sc, "name"),
                "custom",
                CustomJson.Str(sc, "base"),
                string.Empty,
                string.Empty,
                DataDir: CustomJson.Str(sc, "dataDir"));
        }

        var manifest = e.TryGetProperty("manifest", out var m) && m.ValueKind == JsonValueKind.Object
            ? ParseManifest(m)
            : null;

        List<CustomProbeSite> sites = new();
        List<CustomProbeLive> lives = new();
        if (e.TryGetProperty("results", out var results) && results.ValueKind == JsonValueKind.Object)
        {
            sites = ParseProbeSites(results);
            lives = ParseProbeLives(results);
        }

        string? liveName = null;
        int? liveChannelCount = null;
        if (e.TryGetProperty("liveResult", out var lr) && lr.ValueKind == JsonValueKind.Object)
        {
            liveName = CustomJson.StrOrNull(lr, "name");
            liveChannelCount = CustomJson.IntOrNull(lr, "channelCount");
        }

        return new CustomConfirmResult(
            sourceConfig,
            manifest,
            ParseLiveImport(e),
            sites,
            lives,
            CustomJson.StringList(e, "enabledSites"),
            CustomJson.StringList(e, "enabledLives"),
            liveName,
            liveChannelCount);
    }
}
