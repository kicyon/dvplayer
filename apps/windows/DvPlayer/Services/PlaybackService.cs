using DvPlayer.Player;

namespace DvPlayer.Services;

/// <summary>
/// 播放协调层：取播放源 → 交给 mpv → 回写进度。
///
/// 这里**只认 <see cref="PlaySourceDto"/>**，不关心底层是飞牛还是 Emby：
/// 两个适配器都把「直链 + 请求头 + 续播点 + 轨道」填成同一个形状，
/// 播放器因此只需要一份实现。
/// </summary>
public static class Playback
{
    public static async Task<(PlaySourceDto? Source, string? Error)> ResolveAsync(string itemId)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return (null, "未连接媒体源。");
        }

        var result = await Task.Run(() => core.PlaySource(itemId)).ConfigureAwait(false);
        return result.Ok && result.Data is not null
            ? (result.Data, null)
            : (null, result.Error ?? "取播放地址失败");
    }

    /// <summary>
    /// 把统一的播放源翻译成 mpv 的启动参数。
    /// <paramref name="startOverride"/> 非空时以它为准、不受「从上次位置继续」
    /// 开关门控（详情页「重头看」传 0，显式续播入口传记录位置）。
    /// 裁决规则（含片尾守卫）见 <see cref="PlaybackStart.Resolve"/>。
    /// </summary>
    public static MpvLaunch ToLaunch(PlaySourceDto source, double? startOverride = null)
    {
        var start = PlaybackStart.Resolve(
            source, startOverride, AppServices.Instance.Settings.ResumePlayback);

        var headers = (source.Headers ?? new List<HttpHeaderDto>())
            .Select(h => new MpvHeader(h.Name, h.Value))
            .ToList();

        return new MpvLaunch(
            source.Url,
            headers,
            start,
            string.IsNullOrWhiteSpace(source.Title) ? null : source.Title,
            IsNetwork: source.Url.StartsWith("http", StringComparison.OrdinalIgnoreCase),
            Proxy: string.IsNullOrWhiteSpace(source.Proxy) ? null : source.Proxy.Trim(),
            AudioFileUrl: string.IsNullOrWhiteSpace(source.AudioUrl) ? null : source.AudioUrl.Trim(),
            DecryptionKey: string.IsNullOrWhiteSpace(source.DecryptionKey) ? null : source.DecryptionKey.Trim());
    }

    /// <summary>
    /// 回写进度。失败不打扰用户：网络抖动、播完退出都可能失败。
    /// </summary>
    /// <returns>上报任务。关窗时可以等一下，别让进程退出把它带走。</returns>
    public static Task Report(
        string itemId, double positionSeconds, double durationSeconds, bool stopped = false)
    {
        var core = AppServices.Instance.Core;
        if (core is null || string.IsNullOrEmpty(itemId))
        {
            Trace.Write("report skipped: 未连接或 itemId 为空");
            return Task.CompletedTask;
        }

        var position = (long)Math.Max(0, positionSeconds);
        var duration = (long)Math.Max(0, durationSeconds);
        return Task.Run(() =>
        {
            // 关窗 / 播完要发 Stopped：Emby 收到它才落 UserData。
            var result = stopped
                ? core.ReportStopped(itemId, position, duration)
                : core.ReportProgress(itemId, position, duration);
            Trace.Write(result.Ok
                ? $"report ok  item={itemId[..Math.Min(8, itemId.Length)]} pos={position} dur={duration} stopped={stopped}"
                : $"report fail item={itemId[..Math.Min(8, itemId.Length)]} pos={position} dur={duration} stopped={stopped} err={result.Error}");
        });
    }
}

/// <summary>应用运行日志：%LOCALAPPDATA%\dvplayer\player.log。</summary>
internal static class Trace
{
    private static readonly object Gate = new();

    private static string Path => System.IO.Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "dvplayer", "player.log");

    public static void Write(string line)
    {
        try
        {
            lock (Gate)
            {
                var log = Path;
                System.IO.Directory.CreateDirectory(System.IO.Path.GetDirectoryName(log)!);

                // 超过 4MB 轮转一份：播放链路每集都写，长时间用下来会无限长。
                var info = new System.IO.FileInfo(log);
                if (info.Exists && info.Length > 4 * 1024 * 1024)
                {
                    System.IO.File.Move(log, log + ".1", overwrite: true);
                }

                System.IO.File.AppendAllText(log, $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} {line}{Environment.NewLine}");
            }
        }
        catch (Exception)
        {
            // 日志写不了不影响播放。
        }
    }
}
