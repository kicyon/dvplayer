using System;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;

namespace DvPlayer.Services;

/// <summary>一次下载进度快照，给 UI 显示百分比 / 已下载 / 速度。</summary>
public sealed record UpdateDownloadProgress(
    long BytesRead, long TotalBytes, double BytesPerSecond, bool Verifying = false);

/// <summary>
/// 应用内更新（Windows）：下载 win-x64-setup.exe，校验 GitHub API 给出的
/// SHA-256，静默启动 Inno 安装。
///
/// 安装需要管理员权限，会弹一次 UAC；Inno 脚本带 <c>CloseApplications=yes</c>，
/// 本进程先退出，安装器替换文件后再由安装器自己拉起新版本。
/// </summary>
public static class UpdateInstaller
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromMinutes(10) };

    public static string TempSetupPath(string version) => Path.Combine(
        Path.GetTempPath(), "dvplayer-update", $"DvPlayer-{version}-win-x64-setup.exe");

    /// <summary>
    /// 下载安装包到临时目录并校验；返回本机路径。
    /// <paramref name="expectedSha256"/> 来自直连 GitHub API，代理换了包也过不去。
    /// </summary>
    public static async Task<string> DownloadAsync(
        string assetUrl, string? proxy, string version,
        string? expectedSha256, long? expectedSize, CancellationToken cancel,
        IProgress<UpdateDownloadProgress>? progress = null)
    {
        if (string.IsNullOrWhiteSpace(expectedSha256))
        {
            throw new InvalidOperationException("更新包缺少校验信息，请点「自己下载」。");
        }

        var path = TempSetupPath(version);
        var directory = Path.GetDirectoryName(path)!;
        Directory.CreateDirectory(directory);
        CleanupOldSetups(directory, path);
        try
        {
            File.Delete(path);
        }
        catch (Exception)
        {
            // 旧文件被占用就算了，下面会写失败并提示。
        }

        var url = UpdateProxy.Apply(assetUrl, proxy);
        using var response = await Http
            .GetAsync(url, HttpCompletionOption.ResponseHeadersRead, cancel)
            .ConfigureAwait(false);
        response.EnsureSuccessStatusCode();

        // 代理可能不回 Content-Length，退回 GitHub API 给出的大小。
        var totalBytes = response.Content.Headers.ContentLength ?? expectedSize ?? 0;
        long bytesRead = 0;
        double bytesPerSecond = 0;
        await using (var source = await response.Content.ReadAsStreamAsync(cancel)
                         .ConfigureAwait(false))
        await using (var target = File.Create(path))
        {
            var buffer = new byte[81920];
            long lastReportedBytes = 0;
            var clock = Stopwatch.StartNew();

            while (true)
            {
                var read = await source.ReadAsync(buffer.AsMemory(), cancel)
                    .ConfigureAwait(false);
                if (read == 0)
                {
                    break;
                }

                await target.WriteAsync(buffer.AsMemory(0, read), cancel)
                    .ConfigureAwait(false);
                bytesRead += read;

                // 每 ~100ms 或每跨 1% 才报一次，别让 UI 被每次读盘刷爆。
                var elapsed = clock.Elapsed;
                var percentNow = totalBytes > 0 ? (int)(100.0 * bytesRead / totalBytes) : 0;
                var percentOld = totalBytes > 0 ? (int)(100.0 * lastReportedBytes / totalBytes) : 0;
                if (progress is not null &&
                    (elapsed.TotalMilliseconds >= 100 || percentNow != percentOld))
                {
                    if (elapsed.TotalSeconds > 0)
                    {
                        bytesPerSecond = (bytesRead - lastReportedBytes) / elapsed.TotalSeconds;
                    }
                    progress.Report(new UpdateDownloadProgress(bytesRead, totalBytes, bytesPerSecond));
                    lastReportedBytes = bytesRead;
                    clock.Restart();
                }
            }

            // 最后一小段可能没触发上面的节流，补一次让进度条走到 100%。
            if (progress is not null && bytesRead != lastReportedBytes)
            {
                var elapsed = clock.Elapsed;
                if (elapsed.TotalSeconds > 0)
                {
                    bytesPerSecond = (bytesRead - lastReportedBytes) / elapsed.TotalSeconds;
                }
                progress.Report(new UpdateDownloadProgress(bytesRead, totalBytes, bytesPerSecond));
            }
        }

        // 下载结束、进入 SHA-256 校验：让 UI 从确定进度条切回不确定转圈。
        progress?.Report(new UpdateDownloadProgress(bytesRead, totalBytes, 0, Verifying: true));

        var length = new FileInfo(path).Length;
        if (expectedSize is > 0 && length != expectedSize)
        {
            DeleteQuietly(path);
            throw new InvalidOperationException("下载的安装包大小不对。");
        }

        string actual;
        await using (var stream = File.OpenRead(path))
        {
            var hash = await SHA256.HashDataAsync(stream, cancel).ConfigureAwait(false);
            actual = Convert.ToHexString(hash).ToLowerInvariant();
        }

        if (!string.Equals(actual, expectedSha256, StringComparison.OrdinalIgnoreCase))
        {
            DeleteQuietly(path);
            throw new InvalidOperationException("安装包校验失败（SHA-256 不一致）。");
        }

        return path;
    }

    /// <summary>进度百分比，0-100；拿不到总大小时返回 0。</summary>
    public static int ProgressPercent(UpdateDownloadProgress p) =>
        p.TotalBytes > 0 ? (int)(100.0 * p.BytesRead / p.TotalBytes) : 0;

    /// <summary>一行中文进度文字：弹窗和设置页的关于区共用。</summary>
    public static string FormatProgressText(string version, UpdateDownloadProgress p)
    {
        const double mb = 1024.0 * 1024.0;
        var head = p.TotalBytes > 0 ? $"{ProgressPercent(p)}% · " : "";
        var size = p.TotalBytes > 0
            ? $"{p.BytesRead / mb:0.0} / {p.TotalBytes / mb:0.0} MB"
            : $"{p.BytesRead / mb:0.0} MB";
        var megaBytesPerSecond = p.BytesPerSecond / mb;
        var speed = megaBytesPerSecond >= 0.1
            ? $"{megaBytesPerSecond:0.0} MB/s"
            : $"{p.BytesPerSecond / 1024.0:0} KB/s";
        return $"正在下载 v{version} · {head}{size} · {speed}";
    }

    /// <summary>
    /// 启动静默安装并退出本进程；安装完成后由 Inno 的 [Run] 项重新打开应用。
    /// 用户取消 UAC 时抛 <see cref="System.ComponentModel.Win32Exception"/>。
    /// </summary>
    public static void RunAndExit(string setupPath)
    {
        var info = new ProcessStartInfo(setupPath)
        {
            UseShellExecute = true,
            Verb = "runas",
            Arguments = "/SILENT /SUPPRESSMSGBOXES /NORESTART /CLOSEAPPLICATIONS /SP-",
            WorkingDirectory = Path.GetDirectoryName(setupPath) ?? "",
        };

        _ = Process.Start(info)
            ?? throw new InvalidOperationException("无法启动安装程序。");

        System.Windows.Application.Current.Shutdown();
    }

    /// <summary>清掉以前版本残留的安装包，避免 %TEMP% 越积越多。</summary>
    private static void CleanupOldSetups(string directory, string current)
    {
        try
        {
            foreach (var file in Directory.EnumerateFiles(
                         directory, "DvPlayer-*-win-x64-setup.exe"))
            {
                if (string.Equals(file, current, StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                DeleteQuietly(file);
            }
        }
        catch (Exception)
        {
            // 清理失败不影响本次更新。
        }
    }

    private static void DeleteQuietly(string path)
    {
        try
        {
            File.Delete(path);
        }
        catch (Exception)
        {
            // 安装器还在用旧文件时删不掉，下次再清。
        }
    }
}
