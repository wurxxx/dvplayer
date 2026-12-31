using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Windows.Media.Imaging;

namespace DvPlayer.Services;

/// <summary>
/// 海报加载：飞牛的图片接口只认 <c>Authorization</c> 头，不能把 URL 直接丢给
/// <see cref="System.Windows.Controls.Image"/>，所以这里自己下字节、落盘缓存、再解码。
/// </summary>
public static class PosterLoader
{
    private static readonly HttpClient Http = new(new HttpClientHandler
    {
        AutomaticDecompression = System.Net.DecompressionMethods.All,
    })
    { Timeout = TimeSpan.FromSeconds(30) };
    private static readonly Dictionary<string, HttpClient> Proxied = new();

    /// <summary>
    /// 和共享核心的 authenticated_http_client 用同一个身份头。飞牛 / Emby
    /// 前面的反代或 WAF 会拦截空 UA（403），核心接口能过、海报却全挂就是这里漏了。
    /// </summary>
    private static readonly string UserAgent = $"DVPlayer/{AppServices.AppVersion}";

    /// <summary>按服务器的代理设置挑 HttpClient：海报请求和播放请求走同一个代理。</summary>
    private static HttpClient ClientFor(string? proxy)
    {
        var value = proxy?.Trim();
        if (string.IsNullOrEmpty(value))
        {
            return Http;
        }

        var address = value.Contains("://", StringComparison.Ordinal) ? value : "http://" + value;
        lock (Gate)
        {
            if (Proxied.TryGetValue(address, out var cached))
            {
                return cached;
            }

            try
            {
                var handler = new HttpClientHandler
                {
                    Proxy = new System.Net.WebProxy(address),
                    UseProxy = true,
                    AutomaticDecompression = System.Net.DecompressionMethods.All,
                };
                var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(30) };
                Proxied[address] = client;
                return client;
            }
            catch (UriFormatException)
            {
                // 代理写得不像地址：这张图直连，别让海报拖垮页面。
                Trace.Write($"poster proxy invalid {address}");
                return Http;
            }
        }
    }

    private static readonly Dictionary<string, BitmapSource> Memory = new();
    private static readonly LinkedList<string> MemoryOrder = new();
    private static readonly Dictionary<string, Task<BitmapSource?>> Pending = new();
    private static readonly object Gate = new();
    private static readonly SemaphoreSlim LibraryArtworkSlots = new(6, 6);

    /// <summary>
    /// 界面 DPI 比例（1 = 100%）。调用方传的是 DIP 宽度，实际解码 / 服务端
    /// 缩放要按物理像素来，125% / 150% 下才不会放大发虚。
    /// </summary>
    public static double DpiScale { get; set; } = 1;

    /// <summary>
    /// 每个磁盘缓存文件一把锁。同一张海报会被不同解码宽度同时请求
    /// （Hero 底图 1280 + 海报卡 400），<see cref="Pending"/> 的 key 带宽度挡不住，
    /// 两个下载会抢同一个 <c>.img.part</c>，后到的那个报
    /// 「being used by another process」直接失败，图就丢了。
    /// 磁盘上只有一份原图，读写串行化即可。
    /// </summary>
    private static readonly Dictionary<string, SemaphoreSlim> FileGates = new();

    private static SemaphoreSlim GateFor(string file)
    {
        lock (Gate)
        {
            if (!FileGates.TryGetValue(file, out var gate))
            {
                gate = new SemaphoreSlim(1, 1);
                FileGates[file] = gate;
            }

            return gate;
        }
    }

    /// <summary>100% 缩放下内存里最多留多少张；高 DPI 会按面积折算减少。</summary>
    private const int MemoryLimit = 240;

    /// <summary>磁盘缓存上限；只看写入时间，超出就丢最旧的。海报都是重新下得来的。</summary>
    private const long DiskBudgetBytes = 256L * 1024 * 1024;

    /// <summary>超过这个天数的缓存也清掉，换过片源的老图不会一直躺着。</summary>
    private static readonly TimeSpan DiskMaxAge = TimeSpan.FromDays(30);

    /// <summary>0 表示还没跑过，保证每次启动只清一次。</summary>
    private static int _cleanupStarted;

    /// <summary>
    /// 刚失败的图先冷一会儿（链接过期、站点限流）。滚动、重绘、切回来都会再要
    /// 同一张，立刻重打只会把站点限速拉得更长。
    /// </summary>
    private static readonly Dictionary<string, long> Failed = new();

    private static readonly TimeSpan FailureHold = TimeSpan.FromMinutes(5);

    /// <summary>失败记录上限；过期条目顺手清掉，别让它跟着浏览历史一直涨。</summary>
    private const int FailureLimit = 512;

    private static void RecordPosterOutcome(string key, bool ok)
    {
        lock (Gate)
        {
            if (ok)
            {
                Failed.Remove(key);
                return;
            }

            if (Failed.Count >= FailureLimit)
            {
                var now = Environment.TickCount64;
                foreach (var stale in Failed.Where(pair => pair.Value <= now).Select(pair => pair.Key).ToList())
                {
                    Failed.Remove(stale);
                }

                if (Failed.Count >= FailureLimit)
                {
                    Failed.Clear();
                }
            }

            Failed[key] = Environment.TickCount64 + (long)FailureHold.TotalMilliseconds;
        }
    }

    /// <summary>放进内存缓存并按 LRU 淘汰最旧的。</summary>
    private static void Remember(string key, BitmapSource bitmap)
    {
        lock (Gate)
        {
            Memory[key] = bitmap;
            MemoryOrder.Remove(key);
            MemoryOrder.AddLast(key);

            // 高 DPI 下每张图按面积更大：按 DpiScale² 折算张数，
            // 内存上限和 100% 时大致持平，别让 150% / 200% 涨到 GB 级。
            var scale = Math.Clamp(DpiScale, 0.5, 4);
            var limit = Math.Max(40, (int)Math.Round(MemoryLimit / (scale * scale)));
            while (MemoryOrder.Count > limit)
            {
                var oldest = MemoryOrder.First!.Value;
                MemoryOrder.RemoveFirst();
                Memory.Remove(oldest);
            }
        }
    }

    private static string CacheDir
    {
        get
        {
            var dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "dvplayer",
                "cache");
            Directory.CreateDirectory(dir);
            return dir;
        }
    }

    /// <summary>第一次取图时在后台清一次磁盘缓存，不拖慢当前这张。</summary>
    private static void ScheduleCleanup()
    {
        if (Interlocked.Exchange(ref _cleanupStarted, 1) != 0)
        {
            return;
        }

        _ = Task.Run(CleanDiskCache);
    }

    /// <summary>
    /// 磁盘缓存只增不减会慢慢吃掉用户盘：按总大小（256 MB）和写入时间
    /// （30 天）清，顺带扫掉下载中断留下的 .part。
    ///
    /// 只看写入时间不看访问时间：Windows 上访问时间默认关着，而且每次读图
    /// 回写一遍 mtime 代价更大。海报丢了重下就行。
    /// </summary>
    private static void CleanDiskCache()
    {
        try
        {
            var dir = CacheDir;
            var now = DateTime.UtcNow;

            // 按写入时间从旧到新，超龄或超预算的从这头开始删。
            var entries = new List<(FileInfo File, long Length)>();
            long total = 0;
            foreach (var path in Directory.EnumerateFiles(dir))
            {
                var file = new FileInfo(path);
                var extension = Path.GetExtension(path);

                if (extension.Equals(".part", StringComparison.OrdinalIgnoreCase))
                {
                    // 正在下载的 .part 不能动；停了一小时以上才算半截垃圾。
                    if (now - file.LastWriteTimeUtc > TimeSpan.FromHours(1))
                    {
                        TryDelete(file);
                    }
                    continue;
                }

                if (!extension.Equals(".img", StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                entries.Add((file, file.Length));
                total += file.Length;
            }

            entries.Sort((a, b) => a.File.LastWriteTimeUtc.CompareTo(b.File.LastWriteTimeUtc));
            foreach (var (file, length) in entries)
            {
                var tooOld = now - file.LastWriteTimeUtc > DiskMaxAge;
                if (!tooOld && total <= DiskBudgetBytes)
                {
                    // 后面的只会更新，既不过期也不超预算，不用再删。
                    break;
                }
                if (TryDelete(file))
                {
                    total -= length;
                }
            }

            Trace.Write($"poster cache {total / 1024 / 1024}MB");
        }
        catch (Exception ex)
        {
            // 清缓存失败不影响取图，下次启动再说。
            Trace.Write($"poster cache clean {ex.Message}");
        }
    }

    private static bool TryDelete(FileInfo file)
    {
        try
        {
            file.Delete();
            return true;
        }
        catch (IOException)
        {
            // 正被读取 / 占用，跳过。
            return false;
        }
        catch (UnauthorizedAccessException)
        {
            return false;
        }
    }

    /// <summary>
    /// 取图。<paramref name="width"/> 是 DIP 宽度：卡片 400 就够，
    /// 详情页的横版背景要 1280，不然铺满窗口会糊。
    /// 实际请求按 <see cref="DpiScale"/> 换成物理像素。
    /// </summary>
    public static Task<BitmapSource?> LoadAsync(string? posterPath, int width = 400)
        => LoadScopedAsync(posterPath, width, AppServices.Instance.Core, null);

    internal static Task<BitmapSource?> LoadScopedAsync(
        string? posterPath, int width, MediaCore? core, string? cacheScope)
    {
        if (string.IsNullOrWhiteSpace(posterPath))
        {
            return Task.FromResult<BitmapSource?>(null);
        }

        ScheduleCleanup();

        var scale = Math.Clamp(DpiScale, 0.5, 4);
        var pixels = Math.Max(1, (int)Math.Round(width * scale));
        var key = $"{core?.InstanceId}:{cacheScope}:{pixels}:{posterPath}";

        lock (Gate)
        {
            if (Memory.TryGetValue(key, out var cached))
            {
                return Task.FromResult<BitmapSource?>(cached);
            }

            if (Pending.TryGetValue(key, out var running))
            {
                return running;
            }

            if (Failed.TryGetValue(key, out var retryAt))
            {
                if (retryAt > Environment.TickCount64)
                {
                    return Task.FromResult<BitmapSource?>(null);
                }

                Failed.Remove(key);
            }

            var task = Task.Run(async () =>
            {
                var bitmap = await LoadCoreAsync(posterPath, key, pixels, core, cacheScope)
                    .ConfigureAwait(false);
                RecordPosterOutcome(key, bitmap is not null);
                return bitmap;
            });
            Pending[key] = task;
            return task;
        }
    }

    private static async Task WriteCacheAsync(string file, byte[] bytes)
    {
        // 原子写：半截文件会被下一次 File.Exists 当成有效图，
        // 解码失败后这张海报就永久空白。
        var temp = file + ".part";
        await File.WriteAllBytesAsync(temp, bytes).ConfigureAwait(false);
        File.Move(temp, file, overwrite: true);
    }

    private static async Task<BitmapSource?> LoadCoreAsync(
        string posterPath, string key, int width, MediaCore? core, string? cacheScope)
    {
        var limited = cacheScope is not null;
        if (limited) await LibraryArtworkSlots.WaitAsync().ConfigureAwait(false);
        try
        {
            if (core is null)
            {
                return null;
            }

            // 带上解码宽度：飞牛 / Emby 会在服务端缩放，下载量能小两个数量级。
            var source = await Task.Run(() => core.ImageSource(posterPath, width))
                .ConfigureAwait(false);
            if (!source.Ok || source.Data is null)
            {
                Trace.Write($"poster src fail {source.Error}");
                return null;
            }

            // 核心已按图片域策略下载并解密，返回的是内存里的 data URL。解出来的字节
            // 按核心 URL 落盘一份：访客图片要先建图片协议会话再 AES 解密，每轮
            // 首页都重来一遍，用户看到的就是封面一直在转。
            if (source.Data.Url.StartsWith("data:image/", StringComparison.Ordinal))
            {
                var inlineFile = Path.Combine(CacheDir, Hash("inline:" + posterPath) + ".img");
                var inlineGate = GateFor(inlineFile);
                byte[]? inlineBytes;
                await inlineGate.WaitAsync().ConfigureAwait(false);
                try
                {
                    if (File.Exists(inlineFile))
                    {
                        inlineBytes = await File.ReadAllBytesAsync(inlineFile).ConfigureAwait(false);
                    }
                    else
                    {
                        var comma = source.Data.Url.IndexOf(',');
                        if (comma < 0 || source.Data.Url[..comma] is not
                            ("data:image/jpeg;base64" or "data:image/png;base64" or "data:image/webp;base64")
                            || source.Data.Url.Length - comma - 1 > 2796204) return null;
                        inlineBytes = Convert.FromBase64String(source.Data.Url[(comma + 1)..]);
                        await WriteCacheAsync(inlineFile, inlineBytes).ConfigureAwait(false);
                    }
                }
                finally
                {
                    inlineGate.Release();
                }

                var decoded = Decode(inlineBytes, width, 1440);
                if (decoded is not null)
                {
                    Remember(key, decoded);
                    return decoded;
                }

                // 半截 / 解不了的缓存删掉，下次重新向核心要。
                try { File.Delete(inlineFile); } catch (IOException) { }
                return null;
            }

            // 本地源 / 挂载源给的是 file://：HttpClient 不认这个协议，直接读盘，
            // 不写 HTTP 下载缓存；内存里的海报缓存仍按路径复用。
            if (!string.IsNullOrEmpty(source.Data.ObjectId))
            {
                var objectPath = await SyncObjectCache.FetchAsync(source.Data.ObjectId).ConfigureAwait(false);
                if (string.IsNullOrEmpty(objectPath) || !File.Exists(objectPath))
                {
                    Trace.Write($"poster object unavailable {posterPath}");
                    return null;
                }
                try
                {
                    byte[] objectBytes;
                    if (cacheScope is not null)
                    {
                        await using var objectStream = File.OpenRead(objectPath);
                        using var objectTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                        objectBytes = await LibraryCollagePolicy.ReadBoundedAsync(
                            objectStream, LibraryCollagePolicy.MaxImageBytes, objectTimeout.Token).ConfigureAwait(false);
                    }
                    else objectBytes = await File.ReadAllBytesAsync(objectPath).ConfigureAwait(false);
                    var objectBitmap = Decode(objectBytes, width, cacheScope is null ? 0 : 1440);
                    if (objectBitmap is not null) Remember(key, objectBitmap);
                    return objectBitmap;
                }
                catch (Exception ex)
                {
                    Trace.Write($"poster object {posterPath} {ex.Message}");
                    return null;
                }
            }

            if (source.Data.Url.StartsWith("file:", StringComparison.OrdinalIgnoreCase))
            {
                try
                {
                    var localPath = LocalFilePath(source.Data.Url);
                    if (localPath is null)
                    {
                        Trace.Write($"poster local bad url {source.Data.Url}");
                        return null;
                    }
                    byte[] localBytes;
                    if (cacheScope is not null)
                    {
                        await using var fileStream = File.OpenRead(localPath);
                        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                        localBytes = await LibraryCollagePolicy.ReadBoundedAsync(
                            fileStream, LibraryCollagePolicy.MaxImageBytes, timeout.Token).ConfigureAwait(false);
                    }
                    else localBytes = await File.ReadAllBytesAsync(localPath).ConfigureAwait(false);
                    var localBitmap = Decode(localBytes, width, cacheScope is null ? 0 : 1440);
                    if (localBitmap is not null)
                    {
                        Remember(key, localBitmap);
                    }
                    else
                    {
                        Trace.Write($"poster decode local {posterPath}");
                    }
                    return localBitmap;
                }
                catch (Exception ex)
                {
                    Trace.Write($"poster local {posterPath} {ex.Message}");
                    return null;
                }
            }

            // 磁盘键不含鉴权头（见 LibraryCollagePolicy.PosterDiskKey）：token 随
            // 登录会话轮换，进键会让重启后整组拼贴海报在磁盘上 miss 重下；
            // headers 只影响鉴权，鉴权失败根本走不到写盘。proxy 仍参与键。
            var diskKey = cacheScope is null ? source.Data.Url
                : LibraryCollagePolicy.PosterDiskKey(
                    cacheScope, source.Data.Url, source.Data.Headers, source.Data.Proxy);
            var file = Path.Combine(CacheDir, Hash(diskKey) + ".img");
            var fileGate = GateFor(file);

            async Task<byte[]?> DownloadAsync()
            {
                using var request = new HttpRequestMessage(HttpMethod.Get, source.Data.Url);
                var hasUserAgent = false;
                foreach (var header in source.Data.Headers)
                {
                    // 源自带的 UA 优先（自定义源抓图可能要求特定 UA），没有就用客户端身份。
                    if (header.Name.Equals("User-Agent", StringComparison.OrdinalIgnoreCase))
                    {
                        hasUserAgent = true;
                    }
                    request.Headers.TryAddWithoutValidation(header.Name, header.Value);
                }
                if (!hasUserAgent)
                {
                    request.Headers.TryAddWithoutValidation("User-Agent", UserAgent);
                }

                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                using var response = await ClientFor(source.Data.Proxy)
                    .SendAsync(request, cacheScope is null ? HttpCompletionOption.ResponseContentRead
                        : HttpCompletionOption.ResponseHeadersRead, timeout.Token).ConfigureAwait(false);
                if (!response.IsSuccessStatusCode)
                {
                    Trace.Write($"poster http {(int)response.StatusCode} {posterPath}");
                    return null;
                }

                if (cacheScope is not null)
                {
                    if (response.Content.Headers.ContentLength > LibraryCollagePolicy.MaxImageBytes) return null;
                    await using var stream = await response.Content.ReadAsStreamAsync(timeout.Token).ConfigureAwait(false);
                    return await LibraryCollagePolicy.ReadBoundedAsync(
                        stream, LibraryCollagePolicy.MaxImageBytes, timeout.Token).ConfigureAwait(false);
                }
                return await response.Content.ReadAsByteArrayAsync(timeout.Token).ConfigureAwait(false);
            }

            byte[]? bytes;
            var fromCache = false;
            await fileGate.WaitAsync().ConfigureAwait(false);
            try
            {
                if (File.Exists(file))
                {
                    fromCache = true;
                    if (cacheScope is not null)
                    {
                        await using var cachedStream = File.OpenRead(file);
                        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                        bytes = await LibraryCollagePolicy.ReadBoundedAsync(
                            cachedStream, LibraryCollagePolicy.MaxImageBytes, timeout.Token).ConfigureAwait(false);
                    }
                    else bytes = await File.ReadAllBytesAsync(file).ConfigureAwait(false);
                }
                else
                {
                    bytes = await DownloadAsync().ConfigureAwait(false);
                    if (bytes is null) return null;
                    await WriteCacheAsync(file, bytes).ConfigureAwait(false);
                }
            }
            finally
            {
                fileGate.Release();
            }

            var bitmap = Decode(bytes, width, cacheScope is null ? 0 : 1440);
            if (bitmap is null && fromCache)
            {
                // 旧版本缓存过的格式平台解不了（例如无 Accept 时下载的 WebP）：
                // 删掉后按当前请求头重下一次，不要让这张图永久空白。
                try { File.Delete(file); } catch (IOException) { }
                await fileGate.WaitAsync().ConfigureAwait(false);
                try
                {
                    bytes = await DownloadAsync().ConfigureAwait(false);
                    if (bytes is not null)
                    {
                        await WriteCacheAsync(file, bytes).ConfigureAwait(false);
                        bitmap = Decode(bytes, width, cacheScope is null ? 0 : 1440);
                    }
                }
                finally
                {
                    fileGate.Release();
                }
            }

            if (bitmap is null)
            {
                // 坏缓存（半截 / 不支持的格式）删掉，下次重新下载。
                try { File.Delete(file); } catch (IOException) { }
            }
            else
            {
                Remember(key, bitmap);
            }

            return bitmap;
        }
        catch (Exception ex)
        {
            // 海报失败不影响主流程，调用方回退到渐变占位。
            Trace.Write($"poster err {posterPath} {ex.Message}");
            return null;
        }
        finally
        {
            if (limited) LibraryArtworkSlots.Release();
            lock (Gate)
            {
                Pending.Remove(key);
            }
        }
    }


    /// <summary>
    /// 把核心给的 file URL 还原成 Windows 路径。核心按 URL 规则把盘符冒号
    /// 编码成了 %3A（<c>file:///D%3A/a.jpg</c>），直接交给 <see cref="Uri.LocalPath"/>
    /// 会把 D: 当成普通目录，拼出 <c>D:\D:\...</c>。
    /// </summary>
    private static string? LocalFilePath(string url)
    {
        if (!url.StartsWith("file:", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }
        var rest = url["file:".Length..].TrimStart('/');
        // 盘符：D%3A/a.jpg
        rest = Uri.UnescapeDataString(rest);
        if (rest.Length >= 2 && char.IsLetter(rest[0]) && rest[1] == ':')
        {
            return rest.Replace('/', Path.DirectorySeparatorChar);
        }
        // 剩下的当作 UNC 主机 + 共享名。
        return ("//" + rest).Replace('/', Path.DirectorySeparatorChar);
    }

    private static BitmapSource? Decode(byte[] bytes, int width, int maxHeight = 0)
    {
        try
        {
            // 有些图床即使没协商编码也直接回 gzip（Content-Type 仍是 image/jpeg）。
            // WIC 只认图片魔数，先在内存里解开再交给解码器。
            if (bytes.Length >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b)
            {
                using var compressed = new MemoryStream(bytes);
                using var gzip = new System.IO.Compression.GZipStream(
                    compressed, System.IO.Compression.CompressionMode.Decompress);
                using var inflated = new MemoryStream();
                gzip.CopyTo(inflated);
                bytes = inflated.ToArray();
            }

            // 原图比要求的小时不要放大解码：先糊一次再缩回去只会更软。
            int natural;
            int naturalHeight;
            using (var probe = new MemoryStream(bytes))
            {
                var frame = BitmapFrame.Create(probe, BitmapCreateOptions.DelayCreation, BitmapCacheOption.None);
                natural = frame.PixelWidth;
                naturalHeight = frame.PixelHeight;
            }

            using var stream = new MemoryStream(bytes);
            var image = new BitmapImage();
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.CreateOptions = BitmapCreateOptions.IgnoreColorProfile;
            image.DecodePixelWidth = Math.Min(width, natural);
            if (maxHeight > 0)
            {
                var scale = Math.Min(1, Math.Min((double)width / natural, (double)maxHeight / naturalHeight));
                image.DecodePixelWidth = Math.Max(1, (int)(natural * scale));
                image.DecodePixelHeight = Math.Max(1, (int)(naturalHeight * scale));
            }
            image.StreamSource = stream;
            image.EndInit();
            image.Freeze();
            return image;
        }
        catch (Exception ex)
        {
            Trace.Write($"poster decode {ex.GetType().Name} {ex.Message}");
            return null;
        }
    }

    private static string Hash(string value)
    {
        var bytes = SHA1.HashData(Encoding.UTF8.GetBytes(value));
        return Convert.ToHexString(bytes).ToLowerInvariant()[..20];
    }
}
