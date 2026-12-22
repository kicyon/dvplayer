using System.Diagnostics;
using System.Globalization;
using System.IO;
using DvPlayer.Services;

namespace DvPlayer.Player;

/// <summary>播放时要带的一个 HTTP 头（飞牛的 Authorization 走这里）。</summary>
public sealed record MpvHeader(string Name, string Value);

/// <summary>
/// 一次播放要交给 mpv 的东西。**不关心源是飞牛还是 Emby**，
/// 上层拿到 <c>PlaySource</c> 后照这里的形状填就行。
/// </summary>
public sealed record MpvLaunch(
    string Url,
    IReadOnlyList<MpvHeader>? Headers = null,
    double StartSeconds = 0,
    string? Title = null,
    bool IsNetwork = true,
    /// <summary>蓝光原盘：URL 是 <c>bd://mpls/&lt;n&gt;</c>，不是磁盘上真实存在的文件。</summary>
    bool IsDisc = false,
    /// <summary>原盘额外参数，例如 <c>--bluray-device=D:\disc.iso</c>。</summary>
    IReadOnlyList<string>? ExtraArgs = null,
    /// <summary>服务器设的 HTTP 代理；空 = 直连。</summary>
    string? Proxy = null,
    /// <summary>ClearKey CENC-DASH 的外挂音轨；交给 mpv `--audio-file`。</summary>
    string? AudioFileUrl = null,
    /// <summary>ClearKey CENC 的临时解密密钥（hex）；交给 lavf demuxer 解密 MOV。</summary>
    string? DecryptionKey = null);

/// <summary>
/// 字幕外观的取值与格式化：设置页、播放页、两个后端共用同一套夹取范围，
/// 避免各写一份、边界值对不上。<see cref="SecondaryScale"/> 已经是
/// 「主字幕字号 × 辅字幕比例」，直接喂给 mpv 的 `secondary-sub-scale`。
/// </summary>
internal readonly record struct SubtitleStyleSettings(
    double Scale,
    double Position,
    double SecondaryScale,
    double SecondaryPosition,
    string Font,
    bool Bold,
    string TextColor,
    double OutlineSize,
    string OutlineColor,
    double ShadowOffset,
    double ShadowSize,
    string ShadowColor,
    bool AssOverride)
{
    public static SubtitleStyleSettings From(DvPlayer.Services.AppSettings settings) =>
        From(settings.EffectiveSubtitleStyle);

    /// <summary>mpv 的 `sub-font` 默认值；「系统默认」下发这个，才能盖掉之前选过的字体。</summary>
    public const string DefaultFontFamily = "sans-serif";

    public static SubtitleStyleSettings From(SubtitleStyle style)
    {
        var normalized = style.Normalized();
        var scale = normalized.Size;
        var ratio = Math.Clamp(normalized.SecondaryRatio, 0.4, 1.2);
        return new SubtitleStyleSettings(
            scale,
            normalized.Position,
            Math.Clamp(scale * ratio, 0.15, 3),
            normalized.SecondaryPosition,
            normalized.ResolvedFontFamily,
            normalized.Bold,
            normalized.MpvTextColor,
            normalized.OutlineSize,
            normalized.OutlineColor,
            normalized.ShadowOffset,
            normalized.ShadowSize,
            normalized.ShadowColor,
            normalized.AssOverride);
    }

    /// <summary>播放页按影片覆盖字号 / 位置时，用全局样式换掉这四项。</summary>
    public SubtitleStyleSettings With(double scale, double position,
                                      double ratio, double secondaryPosition) =>
        this with
        {
            Scale = Math.Clamp(scale, 0.6, 1.6),
            Position = Math.Clamp(position, 0, 100),
            SecondaryScale = Math.Clamp(scale * Math.Clamp(ratio, 0.4, 1.2), 0.15, 3),
            SecondaryPosition = Math.Clamp(secondaryPosition, 0, 100),
        };

    public IEnumerable<(string Name, string Value)> MainOptions()
    {
        yield return ("sub-scale", Format(Scale));
        yield return ("sub-pos", Format(Position));
        yield return ("sub-bold", Bold ? "yes" : "no");
        yield return ("sub-color", TextColor);
        yield return ("sub-outline-size", Format(OutlineSize));
        yield return ("sub-outline-color", OutlineColor);
        yield return ("sub-shadow-offset", Format(ShadowOffset));
        yield return ("sub-shadow-color", ShadowColor);
        // mpv 没有独立的阴影大小，用边框高斯模糊近似「阴影柔和度」。
        yield return ("sub-blur", Format(ShadowSize));
        yield return ("sub-ass-override", AssOverride ? "force" : "scale");
        // mpv 的 `sub-font` 是粘性属性，默认值就是 `sans-serif`；为空
        // （「系统默认」）时也要显式下发，否则播放中切回默认字体不生效。
        yield return ("sub-font", string.IsNullOrWhiteSpace(Font) ? DefaultFontFamily : Font);
    }

    public IEnumerable<(string Name, string Value)> SecondaryOptions()
    {
        yield return ("secondary-sub-scale", Format(SecondaryScale));
        yield return ("secondary-sub-pos", Format(SecondaryPosition));
    }

    public static string Format(double value) =>
        value.ToString("0.###", CultureInfo.InvariantCulture);
}

/// <summary>
/// 启动官方 Windows mpv（shinchiro 构建，带 FEL 合成），用 <c>--wid</c> 挂到
/// <see cref="MpvHost"/> 的窗口里。
///
/// 产品里所有播放能力都来自 mpv 本身：DV P7 FEL 的拆层、EL 合成、gpu-next
/// 的 DV 整形。壳只做窗口托管和 UI，不需要私有补丁（ADR-0001）。
/// </summary>
public sealed class MpvProcess : IMpvEngine
{

    /// <summary>播放缓冲上限（MB）：设置页的值，夹在 128MB–8GB。
    /// `DVPLAYER_BUFFER_MB` 可强制覆盖，供无桌面环境的自检用（压小才看得到未缓冲段）。</summary>
    public static int BufferSizeMb
    {
        get
        {
            var mb = Math.Clamp(
                DvPlayer.Services.AppServices.Instance.Settings.BufferSizeMb, 128, 8192);

            if (int.TryParse(Environment.GetEnvironmentVariable("DVPLAYER_BUFFER_MB"),
                    out var forced) && forced > 0)
            {
                mb = forced;
            }

            return mb;
        }
    }
    private Process? _process;
    private FileStream? _logStream;
    private StreamWriter? _log;
    private MpvIpc? _ipc;
    private int _session;
    private readonly object _gate = new();
    /// <summary>日志流同时被 stdout/stderr 两个回调线程写，必须串行。</summary>
    private readonly object _logGate = new();
    /// <summary>当前日志属于哪一次 Start；旧播放的收尾不能关掉新日志。</summary>
    private int _logSession;

    public bool IsRunning
    {
        get
        {
            var p = _process;
            return p is not null && !p.HasExited;
        }
    }

    /// <summary>当前这次播放的 IPC 通道；连上之前是 null。</summary>
    public MpvIpc? Ipc => _ipc;

    /// <summary>连上 IPC 的任务；<see cref="Start"/> 之后才有值。</summary>
    public Task<bool>? IpcReady { get; private set; }

    // —— IMpvEngine 的显式实现：对外统一成接口，PlayWindow 只认接口 ——

    /// <summary>控制通道。子进程后端就是命名管道 IPC。</summary>
    public IMpvControl? Control => _ipc;

    Task<bool>? IMpvEngine.ControlReady => IpcReady;

    public event EventHandler? Exited;

    /// <summary>播放本地文件。</summary>
    public void Start(IntPtr wid, string file, string? mpvPath = null)
        => Start(wid, new MpvLaunch(file, IsNetwork: false), mpvPath);

    /// <summary>播放任意地址：本地文件或带鉴权头的 HTTP 流。</summary>
    public void Start(IntPtr wid, MpvLaunch launch, string? mpvPath = null)
    {
        if (wid == IntPtr.Zero)
        {
            throw new InvalidOperationException("MpvHost 还没建好窗口。");
        }

        if (!launch.IsNetwork && !launch.IsDisc && !File.Exists(launch.Url))
        {
            throw new FileNotFoundException("找不到媒体文件。", launch.Url);
        }

        Stop();

        var exe = mpvPath ?? FindMpv();
        var pipeName = $"dvplayer-{Environment.ProcessId}-{++_session}";

        var psi = new ProcessStartInfo(exe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            WorkingDirectory = AppContext.BaseDirectory,
        };

        foreach (var arg in BuildArgs(wid, launch, pipeName))
        {
            psi.ArgumentList.Add(arg);
        }

        OpenLog(_session);
        WriteLog("args: " + string.Join(" ", psi.ArgumentList.Select(RedactArg)));

        var process = new Process { StartInfo = psi, EnableRaisingEvents = true };
        process.OutputDataReceived += (_, e) => WriteLog(e.Data);
        process.ErrorDataReceived += (_, e) => WriteLog(e.Data);
        process.Exited += (_, _) => Exited?.Invoke(this, EventArgs.Empty);

        try
        {
            process.Start();
            process.BeginOutputReadLine();
            process.BeginErrorReadLine();

            // 兜底：DvPlayer 被强杀/崩溃时，mpv 也一起结束，不留后台进程。
            ChildProcessJob.Assign(process);
        }
        catch
        {
            // 启动失败（mpv 被删、无权限）：把刚打开的日志流关掉，别留下句柄。
            CloseLog(_session);
            process.Dispose();
            throw;
        }

        lock (_gate)
        {
            _process = process;
        }

        // 命名管道要等 mpv 起来才存在，这里后台重试，不阻塞 UI。
        var ipc = new MpvIpc(pipeName);
        lock (_gate)
        {
            _ipc = ipc;
        }

        IpcReady = ipc.ConnectAsync(TimeSpan.FromSeconds(10));
    }

    public void Stop()
    {
        Process? process;
        MpvIpc? ipc;
        lock (_gate)
        {
            process = _process;
            _process = null;
            ipc = _ipc;
            _ipc = null;
        }

        IpcReady = null;
        ipc?.Dispose();

        if (process is null)
        {
            return;
        }

        try
        {
            if (!process.HasExited)
            {
                process.Kill(entireProcessTree: true);

                // 关窗发生在 UI 线程：Kill 之后不能再同步等（WaitForExit(3000)
                // 最坏卡 3 秒，窗口看起来像没响应）。后台收尾，等输出回调结束再关日志。
                var stopping = _session;
                _ = Task.Run(() => Finish(process, stopping));
                return;
            }
        }
        catch (Exception ex)
        {
            // 已退出 / 无权限 / 进程被系统回收：关窗不能因此失败。
            Debug.WriteLine("[mpv] stop failed: " + ex.Message);
        }

        Finish(process, _session);
    }

    /// <summary>
    /// 等 mpv 真正退出后释放进程和日志流。必须在后台线程调用。
    /// <paramref name="session"/> 用来避免关掉下一次 Start 刚打开的新日志。
    /// </summary>
    private void Finish(Process process, int session)
    {
        try
        {
            process.WaitForExit(3000);
        }
        catch (Exception ex)
        {
            Debug.WriteLine("[mpv] wait exit failed: " + ex.Message);
        }
        finally
        {
            process.Dispose();
            CloseLog(session);
        }
    }

    public void Dispose() => Stop();

    /// <summary>
    /// mpv 日志：%LOCALAPPDATA%\dvplayer\mpv.log。直接双击 exe 时也能看。
    /// </summary>
    public static string LogPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "dvplayer", "mpv.log");

    /// <summary>
    /// mpv 列表选项（`http-header-fields`）的单项转义：`\` 和 `,` 都要逃，
    /// 否则 Jellyfin 的 `Authorization` 会被拆成好几条头。
    /// </summary>
    private static string EscapeListValue(string value) =>
        value.Replace("\\", "\\\\").Replace(",", "\\,");

    /// <summary>
    /// 日志脱敏：鉴权头只留头名，URL 去掉 query 和 userinfo。
    /// mpv 的参数里既有 `--http-header-fields-add=Authorization: ...`，
    /// 也有带 `api_key=` 的直链，原样落盘等于把 token 写进 mpv.log。
    /// </summary>
    private static string RedactArg(string arg)
    {
        if (arg.StartsWith("--http-header-fields", StringComparison.Ordinal))
        {
            var colon = arg.IndexOf(':');
            return colon > 0 ? arg[..(colon + 1)] + " ***" : arg + "=***";
        }

        if (arg.StartsWith("--demuxer-lavf-o", StringComparison.Ordinal))
        {
            return "--demuxer-lavf-o=***";
        }

        if (arg.StartsWith("--audio-file=", StringComparison.Ordinal))
        {
            var fileUrl = arg["--audio-file=".Length..];
            return "--audio-file=" + RedactArg(fileUrl);
        }

        // GetComponents(SchemeAndServer|Path) 只要 scheme/host/port/path，
        // 天然不带 userinfo 和 query，比 UriBuilder 逐个清字段更稳。
        if (arg.StartsWith("http", StringComparison.OrdinalIgnoreCase) &&
            Uri.TryCreate(arg, UriKind.Absolute, out var uri) &&
            (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps))
        {
            return uri.GetComponents(
                UriComponents.SchemeAndServer | UriComponents.Path, UriFormat.UriEscaped);
        }

        return arg;
    }

    private static IEnumerable<string> BuildArgs(IntPtr wid, MpvLaunch launch, string pipeName)
    {
        yield return "--no-config";
        yield return "--vo=gpu-next";                    // DV 整形只在这条路径上（ADR-0003）
        yield return "--hwdec=auto-safe";                // QSV/D3D11VA 可用就用，拿不到就软解

        // 多显卡机器：用户指定了显卡就给 mpv 传 --d3d11-adapter。空 / 找不到
        // （换机、拔了外接卡）都回退自动，不让选卡把播放搞坏。
        var adapter = DvPlayer.Services.VideoAdapters.Match(
            DvPlayer.Services.AppServices.Instance.Settings.VideoAdapter);
        if (adapter is not null)
        {
            yield return "--d3d11-adapter=" + adapter;
        }

        yield return $"--wid={wid.ToInt64()}";           // 挂进壳的 HWND
        yield return "--osc=no";                         // UI 由壳提供
        yield return "--keep-open=yes";                  // 播完留住最后一帧，别闪回桌面
        // 同目录外挂字幕由 SidecarSubtitles 自己找（片名是字幕名前缀也能配），
        // 关掉 mpv 的 exact 自动加载，免得同一张字幕被加两次。
        yield return "--sub-auto=no";

        // 起播先停在第一帧：音频约 0.4 秒就出声，而首帧要 1 秒左右，直接播
        // 会「声音先出来、画面晚约 1 秒」。壳等 `vo-configured` 就绪（或 4 秒
        // 兜底）后才 unpause，声音和画面就一起开始。
        // 无头自检没有真实 VO，收不到 VO 就绪，保持原来的直接播放。
        if (Environment.GetEnvironmentVariable("DVPLAYER_MPV_HEADLESS") != "1")
        {
            yield return "--pause=yes";
        }

        // 远程自检：SSH 会话里没有可用的 D3D 交换链（swapchain 0x887a0022），
        // 用 null 输出让时间轴照常走，五项功能才能按位置验证。
        if (Environment.GetEnvironmentVariable("DVPLAYER_MPV_HEADLESS") == "1")
        {
            yield return "--vo=null";
            yield return "--ao=null";
        }

        // 音频直通 / HDR 直通 / 输出设备从设置带进来：换集重启 mpv 也一直是用户选的。
        var settings = DvPlayer.Services.AppServices.Instance.Settings;
        if (settings.AudioPassthrough)
        {
            yield return "--audio-spdif=ac3,eac3,dts,dts-hd,truehd";
        }

        if (settings.HdrPassthrough)
        {
            yield return "--target-colorspace-hint=yes";
        }

        // HDR 亮度参考：0 = 自动（让 mpv 用显示器 SDR 白点，Windows 实测 80 nit）。
        // 个别显示器观感不同时用户可覆盖；SDR 内容不受影响。
        if (settings.HdrPeakNits > 0)
        {
            yield return "--target-peak=" +
                         settings.HdrPeakNits.ToString(CultureInfo.InvariantCulture);
        }

        if (!string.IsNullOrWhiteSpace(settings.AudioDevice))
        {
            yield return "--audio-device=" + settings.AudioDevice;
        }

        yield return $"--input-ipc-server=\\\\.\\pipe\\{pipeName}";
        yield return "--input-default-bindings=no";      // 快捷键归壳，mpv 不抢键盘
        yield return "--input-vo-keyboard=no";
        // 弹幕 ASS 走第二字幕：默认 strip 会剥掉样式（滚动 / 颜色 / 字号），
        // 弹幕会全挤在顶部中间。
        yield return "--secondary-sub-ass-override=no";

        // 字幕外观：字号用 `sub-scale`（内嵌 ASS 也会跟着缩放），
        // 辅字幕字号 = 主字幕字号 × 用户设的比例。
        var subtitleStyle = SubtitleStyleSettings.From(settings);
        foreach (var (name, value) in subtitleStyle.MainOptions())
        {
            yield return $"--{name}={value}";
        }
        foreach (var (name, value) in subtitleStyle.SecondaryOptions())
        {
            yield return $"--{name}={value}";
        }
        // 自检：libbluray 的调试位只在 mpv 的 trace 级别才全开，查盘内菜单
        // 的鼠标命中 / 页面切换时用它。
        yield return LibMpvProcess.TraceLibbluray
            ? "--msg-level=all=trace"
            : "--msg-level=all=info,vd=v,vf=v,mkv=v,vo/gpu-next=info";

        if (!string.IsNullOrWhiteSpace(launch.Title))
        {
            yield return "--force-media-title=" + launch.Title;
        }

        if (!string.IsNullOrWhiteSpace(launch.DecryptionKey))
        {
            yield return $"--demuxer-lavf-o=decryption_key={launch.DecryptionKey}";
        }

        if (!string.IsNullOrWhiteSpace(launch.AudioFileUrl))
        {
            yield return "--audio-file=" + launch.AudioFileUrl;
        }

        if (launch.IsNetwork)
        {
            // 缓冲大小跟着设置走：默认 512MB，蓝光原盘可以调到 2G / 4G。
            var bufferMb = BufferSizeMb;
            yield return "--cache=yes";
            yield return $"--demuxer-max-bytes={bufferMb}MiB";
            yield return $"--demuxer-max-back-bytes={Math.Max(64, bufferMb / 2)}MiB";
            yield return "--network-timeout=30";

            // 服务器的代理设置：该源的接口、海报和播放请求都走它。
            if (!string.IsNullOrWhiteSpace(launch.Proxy))
            {
                yield return "--http-proxy=" + NormalizeProxy(launch.Proxy);
            }

            // 飞牛、Emby、Jellyfin 都要带鉴权头。`http-header-fields` 是
            // 列表选项，`-add` 的值还是按 `,` 分隔，所以项内逗号（Jellyfin 的
            // `Authorization` 是 `Token="…", Client="…"`）必须转义。
            foreach (var header in launch.Headers ?? Array.Empty<MpvHeader>())
            {
                yield return $"--http-header-fields-add={EscapeListValue($"{header.Name}: {header.Value}")}";
            }
        }

        if (launch.StartSeconds > 1)
        {
            // 小数点必须是 "."：某些区域设置会输出 ","，mpv 会把 --start=12,5 解析错。
            yield return "--start=" + launch.StartSeconds.ToString("0.###", CultureInfo.InvariantCulture);
        }

        // 原盘：`--bluray-device=<iso>`，URL 是 `bd://mpls/<n>`。
        foreach (var arg in launch.ExtraArgs ?? Array.Empty<string>())
        {
            yield return arg;
        }

        yield return launch.Url;
    }

    /// <summary>代理地址允许只写 <c>127.0.0.1:7890</c>，mpv 要完整的 scheme。</summary>
    private static string NormalizeProxy(string proxy)
    {
        var value = proxy.Trim();
        return value.Contains("://", StringComparison.Ordinal) ? value : "http://" + value;
    }

    private static string FindMpv()
    {
        return MpvLocator.Find()
            ?? throw new FileNotFoundException(
                "找不到 mpv.exe。设 DVPLAYER_MPV，或把它放在 exe 旁边的 mpv\\mpv.exe。");
    }

    private void OpenLog(int session)
    {
        var dir = Path.GetDirectoryName(LogPath)!;

        try
        {
            Directory.CreateDirectory(dir);
            var stream = new FileStream(LogPath, FileMode.Create, FileAccess.Write, FileShare.Read);
            var writer = new StreamWriter(stream) { AutoFlush = true };

            lock (_logGate)
            {
                // 上一次 Start 失败可能留下没关的流，先收掉再挂新的。
                try { _log?.Dispose(); } catch (IOException) { }
                _logStream = stream;
                _log = writer;
                _logSession = session;
            }
        }
        catch (IOException)
        {
            // 日志写不了不影响播放。
        }
    }

    private void WriteLog(string? line)
    {
        if (line is null)
        {
            return;
        }

        try
        {
            // stdout 和 stderr 各一个回调线程，StreamWriter 不是线程安全的。
            lock (_logGate)
            {
                _log?.WriteLine(line);
            }
        }
        catch (ObjectDisposedException)
        {
            // 进程在关闭，忽略。
        }
        catch (IOException)
        {
            // 磁盘满 / 日志被占用：写日志失败不能打断播放。
        }

        Debug.WriteLine($"[mpv] {line}");
    }

    private void CloseLog(int session)
    {
        lock (_logGate)
        {
            // 会话已经换了：这是旧播放的收尾，别关掉新一代的日志流。
            if (_logSession != session)
            {
                return;
            }

            try
            {
                _log?.Dispose();
            }
            catch (IOException)
            {
                // 刷盘失败也不能卡住关窗。
            }

            _log = null;
            _logStream = null;
        }
    }
}
