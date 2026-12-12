using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;

namespace DvPlayer.Services;

/// <summary>
/// 文件协议源（SMB / NFS / WebDAV）。先让 Windows 挂载，再把挂载后的本地路径
/// （UNC 或盘符）当作 <c>kind=local</c> 交给共享核心：扫描、海报、季集推断、
/// ISO 原盘全部复用「本地文件夹源」那一套。
///
/// 不把网络客户端编进核心：随包的 mpv 没有 libsmbclient，就算核心能列目录，
/// 播放器也打不开 <c>smb://</c>；挂载以后两边都只认本地路径。
/// </summary>
internal static class NetMount
{
    /// <summary>挂载根（SMB 是 <c>\\host\share</c>，NFS / WebDAV 是盘符），按源 id 记。</summary>
    private static readonly Dictionary<string, string> Mounted = new(StringComparer.OrdinalIgnoreCase);
    /// <summary>已选中但还没挂上的盘符：两个源并发时不能挑到同一个。</summary>
    private static readonly Dictionary<string, string> Reserved = new(StringComparer.OrdinalIgnoreCase);
    /// <summary>正在后台卸载的源：同一 id 立刻重挂时要先等它卸完。</summary>
    private static readonly Dictionary<string, Task> Releasing = new(StringComparer.OrdinalIgnoreCase);
    private static readonly object Gate = new();

    /// <summary>挂载类型；<c>local</c> 不在这里。</summary>
    public static bool IsMount(string kind) =>
        kind is "smb" or "cifs" or "nfs" or "webdav";

    /// <summary>
    /// 地址里可能内联「用户名:密码@」的源类型：SMB / CIFS 由
    /// <see cref="ParseSmb"/> 解析，WebDAV 的 URL 直接交给
    /// <c>WNetAddConnection2</c>（拆进账号密码字段走参数更稳）。NFS 匿名，不拆。
    /// 存盘前剥离（AppSettings）与日志掩码（AppServices）都按这个口径。
    /// </summary>
    public static bool SupportsInlineCredentials(string kind) =>
        kind is "smb" or "cifs" or "webdav";

    /// <summary>把文件协议配置换成核心能用的本地目录；其它类型原样返回。</summary>
    public static SourceConfig Prepare(SourceConfig config)
    {
        var kind = config.Kind.ToLowerInvariant();
        if (!IsMount(kind))
        {
            return config;
        }

        // 这个源刚被删/改地址：后台卸载还没完时先等，否则会复用到旧挂载。
        Task? releasing;
        lock (Gate)
        {
            Releasing.TryGetValue(config.Id, out releasing);
        }

        if (releasing is not null)
        {
            try
            {
                releasing.Wait(TimeSpan.FromSeconds(25));
            }
            catch (Exception)
            {
                // 卸载失败也继续，挂载命令会把真实错误报出来。
            }
        }

        string root;
        string path;

        try
        {
            (root, path) = kind switch
            {
                "smb" or "cifs" => MountSmb(config),
                "nfs" => MountNfs(config),
                _ => MountWebDav(config),
            };
        }
        catch
        {
            // 挂载失败：把预约的盘符还回去，否则下次会白白跳过它。
            lock (Gate)
            {
                Reserved.Remove(config.Id);
            }

            throw;
        }

        if (!Directory.Exists(path))
        {
            // 挂载命令成功但目录读不到（权限/服务没起）：把刚挂上的东西卸掉，
            // 否则盘符被占着又不在 Mounted 里，永远没人释放。
            lock (Gate)
            {
                Reserved.Remove(config.Id);
            }

            Unmount(root);
            throw new NetMountException($"已挂载 {root}，但读不到目录：{path}");
        }

        lock (Gate)
        {
            Mounted[config.Id] = root;
            Reserved.Remove(config.Id);
        }

        return config with
        {
            Kind = "local",
            Base = path,
            Username = string.Empty,
            Password = string.Empty,
        };
    }

    /// <summary>删源 / 换地址时卸载。没挂过就什么也不做。</summary>
    public static void Release(string id)
    {
        string root;
        lock (Gate)
        {
            Reserved.Remove(id);
            if (!Mounted.TryGetValue(id, out var found))
            {
                return;
            }

            Mounted.Remove(id);
            root = found;
        }

        // 卸载命令最坏等 20 秒；删源/改地址发生在 UI 线程，不能同步等。
        var task = Task.Run(() => Unmount(root));

        lock (Gate)
        {
            Releasing[id] = task;
        }

        _ = task.ContinueWith(_ =>
        {
            lock (Gate)
            {
                // 只清自己那一笔：同一 id 可能已经被更新的一轮覆盖。
                if (Releasing.TryGetValue(id, out var current) && current == task)
                {
                    Releasing.Remove(id);
                }
            }
        }, TaskScheduler.Default);
    }

    private static void Unmount(string root)
    {
        try
        {
            if (root.StartsWith(@"\\", StringComparison.Ordinal))
            {
                WNetCancelConnection2(root, 0, true);
            }
            else if (root.Length >= 2 && root[1] == ':')
            {
                Run("net", $"use {root} /delete /y");
            }
        }
        catch
        {
            // 卸载失败不影响删源本身，下次启动会重新挂。
        }
    }

    // ——— SMB ———

    private static (string Root, string Path) MountSmb(SourceConfig config)
    {
        var target = ParseSmb(config.Base, config.Username, config.Password);
        var resource = new NetResource
        {
            Type = ResourceTypeDisk,
            RemoteName = target.Root,
        };

        var code = WNetAddConnection2(
            ref resource,
            string.IsNullOrEmpty(target.Password) ? null : target.Password,
            string.IsNullOrEmpty(target.User) ? null : target.User,
            0);

        // 85 = 本地设备已映射；1219 = 已用另一套凭据连着同一个共享。
        if (code is not (0 or ErrorAlreadyAssigned or ErrorSessionCredentialConflict))
        {
            throw new NetMountException(
                $"SMB 连接失败（{code}）：{new Win32Exception(code).Message}\n{target.Root}");
        }

        return (target.Root, target.Path);
    }

    /// <summary>
    /// 拆 SMB 地址：返回挂载根 / 子路径与生效的账号密码。凭据可以来自
    /// 账号密码字段，也可以内联在地址里（「用户名:密码@」，见
    /// <see cref="SplitInlineCredentials"/>，两者取值优先级一致）。
    /// internal：测试工程要钉「先剥离再挂」与「直接挂」结果一致。
    /// </summary>
    internal static SmbTarget ParseSmb(string raw, string username, string password)
    {
        var text = raw.Trim();
        foreach (var prefix in new[] { "smb://", "cifs://" })
        {
            if (text.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
            {
                text = text[prefix.Length..];
                break;
            }
        }

        text = text.Replace('\\', '/');
        if (text.StartsWith("//", StringComparison.Ordinal))
        {
            text = text[2..];
        }

        var user = username;
        var pass = password;

        // 地址里也可能带「用户名:密码@」，账号密码两项直接写在 @ 前面。
        // 存盘前 AppSettings 会把这一段拆进账号密码字段（SplitInlineCredentials），
        // 两边的判定与取值优先级保持一致。
        var at = text.IndexOf('@');
        if (at > 0 && !text[..at].Contains('/'))
        {
            var credentials = text[..at];
            text = text[(at + 1)..];
            var colon = credentials.IndexOf(':');
            if (user.Length == 0)
            {
                user = Uri.UnescapeDataString(
                    colon >= 0 ? credentials[..colon] : credentials);
            }
            if (pass.Length == 0 && colon >= 0)
            {
                pass = Uri.UnescapeDataString(credentials[(colon + 1)..]);
            }
        }

        var pieces = text.Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (pieces.Length < 2)
        {
            throw new NetMountException("SMB 地址要写到共享名，例如 smb://192.168.1.10/影视");
        }

        var root = $@"\\{pieces[0]}\{pieces[1]}";
        var sub = pieces.Skip(2).ToArray();
        var path = sub.Length == 0 ? root : root + @"\" + string.Join('\\', sub);
        return new SmbTarget(root, path, user, pass);
    }

    /// <summary>
    /// 把地址里内联的「用户名:密码@」拆出来：返回去掉凭据段的地址，以及
    /// 解析出的用户名与密码（percent 解码口径与 <see cref="ParseSmb"/> 相同）。
    ///
    /// 账号密码字段已有值时字段优先、拆出的对应项为空——和 ParseSmb 的取值
    /// 优先级一致，所以「先拆进字段再挂」与「带着内联凭据直接挂」结果相同。
    /// 地址没有凭据段时原样返回；percent 解码口径与 ParseSmb 相同
    /// （UnescapeDataString 对非法转义原样保留，实测不抛）。
    /// </summary>
    public static (string Address, string User, string Password) SplitInlineCredentials(
        string raw, string username, string password)
    {
        var text = raw.Trim();

        // 凭据段只可能在 authority 里：scheme（xxx://）之后、第一个 / 或 \ 之前。
        var start = 0;
        var scheme = text.IndexOf("://", StringComparison.Ordinal);
        if (scheme >= 0)
        {
            start = scheme + "://".Length;
        }

        while (start < text.Length && (text[start] == '/' || text[start] == '\\'))
        {
            start++;
        }

        var end = start;
        while (end < text.Length && text[end] != '/' && text[end] != '\\')
        {
            end++;
        }

        var authority = text.AsSpan(start, end - start);
        var at = authority.IndexOf('@');
        // 与 ParseSmb 的 at > 0 一致：@ 前没有内容不算凭据段。
        if (at <= 0)
        {
            return (text, string.Empty, string.Empty);
        }

        var credentials = authority[..at];
        var colon = credentials.IndexOf(':');
        string inlineUser;
        string inlinePass;
        try
        {
            inlineUser = Uri.UnescapeDataString(
                colon >= 0 ? credentials[..colon].ToString() : credentials.ToString());
            inlinePass = colon >= 0
                ? Uri.UnescapeDataString(credentials[(colon + 1)..].ToString())
                : string.Empty;
        }
        catch (Exception)
        {
            // 实测 UnescapeDataString 对非法转义是原样保留的；这里只作存盘
            // 链路的兜底——真出了意外异常就整段不拆，别让保存失败。
            return (text, string.Empty, string.Empty);
        }

        // 字段优先（ParseSmb 同口径）：字段为空才收编地址里的值。
        var user = username.Length > 0 ? string.Empty : inlineUser;
        var pass = password.Length > 0 ? string.Empty : inlinePass;

        // 只剪掉「凭据@」这一小段，scheme、大小写、斜杠方向都原样保留。
        var stripped = string.Concat(text.AsSpan(0, start), text.AsSpan(start + at + 1));
        return (stripped, user, pass);
    }

    /// <summary>
    /// 日志 / 展示用的地址掩码：authority 里的「用户名:密码@」只留用户名，
    /// 密码换成 <c>***</c>（用户名不算机密，日志里本来就单独记；密码绝不落）。
    /// 没有凭据段、或只有用户名没有密码时原样返回。口径与
    /// <see cref="SplitInlineCredentials"/> 一致。
    /// </summary>
    public static string MaskInlineCredentials(string raw)
    {
        var text = raw.Trim();

        var start = 0;
        var scheme = text.IndexOf("://", StringComparison.Ordinal);
        if (scheme >= 0)
        {
            start = scheme + "://".Length;
        }

        while (start < text.Length && (text[start] == '/' || text[start] == '\\'))
        {
            start++;
        }

        var end = start;
        while (end < text.Length && text[end] != '/' && text[end] != '\\')
        {
            end++;
        }

        var authority = text.AsSpan(start, end - start);
        var at = authority.IndexOf('@');
        if (at <= 0)
        {
            return text;
        }

        var colon = authority[..at].IndexOf(':');
        if (colon < 0)
        {
            // 「用户名@」没有密码，没有可掩的机密。
            return text;
        }

        var user = authority[..colon];
        return string.Concat(
            text.AsSpan(0, start), user, ":***", text.AsSpan(start + at));
    }

    // ——— NFS / WebDAV（走系统命令，报错要说清楚缺什么） ———

    private static (string Root, string Path) MountNfs(SourceConfig config)
    {
        var remote = NfsRemote(config.Base);
        var drive = ReuseOrPickDrive(config.Id);

        if (!Directory.Exists(drive + "\\"))
        {
            // 没装 NFS 客户端时 `mount` 根本不存在，先探一下，别把英文启动异常甩给用户。
            var (hasMount, _) = Run("where", "mount");
            if (!hasMount)
            {
                throw new NetMountException(
                    "NFS 需要先安装 Windows 的「NFS 客户端」功能（设置 → 可选功能），并重启。");
            }

            var (ok, output) = Run("mount", $"-o anon \"{remote}\" {drive}");
            if (!ok)
            {
                throw new NetMountException(
                    $"NFS 挂载失败：{output}\n" +
                    "需要管理员权限；账号不是匿名时请改用 SMB。");
            }
        }

        return (drive, drive + "\\");
    }

    private static string NfsRemote(string raw)
    {
        var text = raw.Trim();
        if (text.StartsWith("nfs://", StringComparison.OrdinalIgnoreCase))
        {
            text = text[6..];
        }

        text = text.Replace('/', '\\');
        // `host:\export` 的冒号是分隔符，不是路径的一部分。
        var colon = text.IndexOf(':');
        if (colon > 0)
        {
            text = text[..colon] + text[(colon + 1)..];
        }

        var pieces = text.Split('\\', StringSplitOptions.RemoveEmptyEntries);
        if (pieces.Length < 2)
        {
            throw new NetMountException("NFS 地址要写到导出目录，例如 nfs://192.168.1.10:/volume1/media");
        }

        return $@"\\{pieces[0]}\{string.Join('\\', pieces.Skip(1))}";
    }

    private static (string Root, string Path) MountWebDav(SourceConfig config)
    {
        var url = config.Base.Trim();
        if (!url.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !url.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            url = "https://" + url;
        }

        var drive = ReuseOrPickDrive(config.Id);
        if (!Directory.Exists(drive + "\\"))
        {
            // 密码交给 Win32 调用：以前拼进 `net use` 命令行，
            // 进程列表里任何本机用户都能看到，密码里的引号还能注入开关。
            var resource = new NetResource
            {
                Type = ResourceTypeDisk,
                LocalName = drive,
                RemoteName = url,
            };

            var code = WNetAddConnection2(
                ref resource,
                string.IsNullOrEmpty(config.Password) ? null : config.Password,
                string.IsNullOrEmpty(config.Username) ? null : config.Username,
                0);

            if (code is not (0 or ErrorAlreadyAssigned or ErrorSessionCredentialConflict))
            {
                throw new NetMountException(
                    $"WebDAV 挂载失败（{code}）：{new Win32Exception(code).Message}\n" +
                    "Windows 需要启用「WebClient」服务（默认关闭），服务器要支持 WebDAV。");
            }
        }

        return (drive, drive + "\\");
    }

    private static string ReuseOrPickDrive(string id)
    {
        lock (Gate)
        {
            if (Mounted.TryGetValue(id, out var existing) &&
                existing is not null &&
                existing.Length >= 2 && existing[1] == ':' &&
                Directory.Exists(existing + "\\"))
            {
                return existing;
            }

            // 同一次挂载重试：继续用已经预约的盘符。
            if (Reserved.TryGetValue(id, out var reserved))
            {
                return reserved;
            }

            var used = new HashSet<string>(
                DriveInfo.GetDrives().Select(d => d.Name.TrimEnd('\\')),
                StringComparer.OrdinalIgnoreCase);

            // 预约但还没挂上的盘符，DriveInfo 看不到，必须自己算进去。
            used.UnionWith(Reserved.Values);

            foreach (var letter in "ZYXWVUTSRQPONMLK")
            {
                var name = letter + ":";
                if (!used.Contains(name))
                {
                    Reserved[id] = name;
                    return name;
                }
            }
        }

        throw new NetMountException("没有空闲盘符可以挂载网络目录");
    }

    // ——— Win32 / 进程 ———

    private const int ResourceTypeDisk = 1;
    private const int ErrorAlreadyAssigned = 85;
    private const int ErrorSessionCredentialConflict = 1219;

    [StructLayout(LayoutKind.Sequential)]
    private struct NetResource
    {
        public int Scope;
        public int Type;
        public int DisplayType;
        public int Usage;

        [MarshalAs(UnmanagedType.LPWStr)]
        public string? LocalName;

        [MarshalAs(UnmanagedType.LPWStr)]
        public string? RemoteName;

        [MarshalAs(UnmanagedType.LPWStr)]
        public string? Comment;

        [MarshalAs(UnmanagedType.LPWStr)]
        public string? Provider;
    }

    [DllImport("mpr.dll", CharSet = CharSet.Unicode)]
    private static extern int WNetAddConnection2(
        ref NetResource netResource, string? password, string? username, int flags);

    [DllImport("mpr.dll", CharSet = CharSet.Unicode)]
    private static extern int WNetCancelConnection2(string name, int flags, bool force);

    private static (bool Ok, string Output) Run(string file, string arguments)
    {
        var info = new ProcessStartInfo(file, arguments)
        {
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true,
        };

        Process? process;
        try
        {
            process = Process.Start(info);
        }
        catch (Exception ex)
        {
            return (false, $"找不到 {file} 命令：{ex.Message}");
        }

        if (process is null)
        {
            return (false, "无法启动 " + file);
        }

        using var handle = process;

        var outTask = process.StandardOutput.ReadToEndAsync();
        var errTask = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(20_000))
        {
            try
            {
                process.Kill(true);
            }
            catch
            {
                // 已经退了。
            }

            return (false, $"{file} 超时（20 秒没有响应）");
        }

        var output = (outTask.GetAwaiter().GetResult() +
                      errTask.GetAwaiter().GetResult()).Trim();
        return (process.ExitCode == 0, output);
    }

    /// <summary>internal：测试工程要直接比对 ParseSmb 的结果。</summary>
    internal readonly record struct SmbTarget(
        string Root, string Path, string User, string Password);
}

internal sealed class NetMountException(string message) : Exception(message);
