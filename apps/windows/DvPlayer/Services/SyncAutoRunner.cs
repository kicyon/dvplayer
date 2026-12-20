using System.IO;
using System.Text.Json;
using System.Text.Json.Nodes;
using DvPlayer.Services;

namespace DvPlayer.Services;

/// <summary>Windows 前台自动同步：只使用设置页同一套分区构造/应用逻辑。</summary>
internal static class SyncAutoRunner
{
    private static int _running;
    private static int _localPending;

    /// <summary>本地媒体库/账号修改后做 5 秒去抖上传，最少间隔 30 秒。</summary>
    internal static void ScheduleLocalChange(int delayMs = 5000)
    {
        if (Interlocked.Exchange(ref _localPending, 1) != 0) return;
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(delayMs).ConfigureAwait(false);
            }
            finally
            {
                Interlocked.Exchange(ref _localPending, 0);
            }
            // 同步的构造/应用会读写共享 AppSettings，必须回到 UI 线程执行；
            // 网络与核心调用仍在 RunIfDueAsync 内通过 Task.Run 下放到后台。
            var dispatcher = System.Windows.Application.Current?.Dispatcher;
            if (dispatcher is not null && !dispatcher.CheckAccess())
                _ = dispatcher.InvokeAsync(() => RunIfDueAsync(false, 30_000, localChange: true));
            else
                _ = RunIfDueAsync(false, 30_000, localChange: true);
        });
    }

    internal static Task<bool> RunIfDueAsync(bool onOpen) =>
        RunIfDueAsync(onOpen, null, false);

    private static bool AllowHttp(AppSettings settings) =>
        settings.SyncAllowHttp ?? (settings.SyncRemoteUrl ?? "").StartsWith("http://", StringComparison.OrdinalIgnoreCase);

    /// 每 7 天最多一次的域/对象垃圾回收；未勾选刮削时跳过对象 GC。
    internal static async Task MaintainIfDueAsync(AppSettings settings, HashSet<string> selected)
    {
        try
        {
            var dataDir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
            var payload = JsonSerializer.Serialize(new
            {
                dataDir,
                remote = new
                {
                    baseUrl = settings.SyncRemoteUrl ?? "",
                    username = settings.SyncUsername ?? "",
                    password = settings.SyncPassword ?? "",
                    allowHttp = AllowHttp(settings),
                    allowSelfSigned = false,
                },
                passphrase = settings.SyncPassphrase ?? "",
                ifDue = true,
                skipObjects = !selected.Contains("scrapes"),
            });
            await Task.Run(() => MediaCore.SyncCall("v2.maintain", payload)).ConfigureAwait(false);
        }
        catch
        {
            // 维护是低优先级任务，失败不阻塞主同步或界面。
        }
    }

    private static async Task<bool> RunIfDueAsync(bool onOpen, int? minIntervalOverride, bool localChange)
    {
        if (Interlocked.CompareExchange(ref _running, 1, 0) != 0) return false;
        try
        {
            var settings = AppServices.Instance.Settings;
            var url = settings.SyncRemoteUrl?.Trim() ?? "";
            var passphrase = settings.SyncPassphrase ?? "";
            if (url.Length == 0 || passphrase.Length < 8) return false;
            var stored = settings.SyncCategories ?? new List<string> { "servers", "scrapes", "player", "history" };
            if (stored.Count == 0) return false;
            var known = new HashSet<string> { "servers", "scrapes", "player", "history" };
            HashSet<string> selected;
            if (stored.All(known.Contains))
            {
                selected = stored.ToHashSet(StringComparer.Ordinal);
            }
            else
            {
                selected = new HashSet<string>(StringComparer.Ordinal);
                if (stored.Contains("servers") || stored.Contains("strm") || stored.Contains("cloudAuth")) selected.Add("servers");
                if (stored.Contains("scrapes")) selected.Add("scrapes");
                if (stored.Contains("player") || stored.Contains("libraries")) selected.Add("player");
                if (stored.Contains("history")) selected.Add("history");
                if (selected.Count == 0) { selected.Add("servers"); selected.Add("scrapes"); selected.Add("player"); selected.Add("history"); }
            }
            var refresh = Math.Max(0, settings.SyncRefreshMinutes ?? 5);
            if (!onOpen && !localChange && refresh == 0) return false;
            var dataDir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
            var minIntervalMs = minIntervalOverride ?? (refresh * 60_000);
            var schedule = JsonNode.Parse(await Task.Run(() => MediaCore.SyncCall("v2.schedule",
                JsonSerializer.Serialize(new { dataDir, minIntervalMs }))));
            if (schedule?["ok"]?.GetValue<bool>() != true ||
                schedule["data"]?["allowed"]?.GetValue<bool>() != true) return false;

            var payload = JsonNode.Parse(DvPlayer.Views.Sync.SyncSettingsCard.BuildPayload(settings, selected))!.AsObject();
            payload["manual"] = false;
            payload["mode"] = "auto";
            var raw = await Task.Run(() => MediaCore.SyncCall("v2.sync", payload.ToJsonString()));
            var root = JsonNode.Parse(raw);
            if (root?["ok"]?.GetValue<bool>() != true) return false;
            var data = root["data"];
            var applied = DvPlayer.Views.Sync.SyncSettingsCard.ApplyPackage(data?["package"], settings, selected);
            settings.Save();
            if (applied.TmdbChanged) _ = DailyService.RefreshAsync(force: true);
            var packageId = data?["packageId"]?.GetValue<string>();
            if (data?["pending"]?.GetValue<bool>() == true && !string.IsNullOrEmpty(packageId))
            {
                var commitRaw = await Task.Run(() => MediaCore.SyncCall("v2.commit",
                    JsonSerializer.Serialize(new { dataDir, packageId })));
                if (JsonNode.Parse(commitRaw)?["ok"]?.GetValue<bool>() != true) return false;
            }
            if (DvPlayer.Views.Sync.SyncSettingsCard.IncludesCloudAuth(selected) &&
                settings.SyncCloudAuthBaselineReset != true)
            {
                settings.SyncCloudAuthBaselineReset = true;
                settings.Save();
            }
            if (selected.Contains("scrapes")) {
                var flushed = await SyncObjectCache.FlushAsync().ConfigureAwait(false);
                // 对象本体上传完成或失效引用被丢弃后，再同步一次让 catalog 元数据对齐。
                if (flushed.Uploaded > 0 || flushed.Dropped > 0) ScheduleLocalChange(35_000);
            }
            await MaintainIfDueAsync(settings, selected).ConfigureAwait(false);
            if (applied.SourcesChanged)
                await AppServices.Instance.ConnectAllAsync().ConfigureAwait(false);
            if (selected.Contains("player"))
            {
                AppServices.Instance.NotifyLibraryCoversChanged();
                AppServices.Instance.NotifyHomeLibrariesChanged();
            }
            if (data?["catalogChanged"]?.GetValue<bool>() == true)
                AppServices.Instance.NotifyCatalogChanged();
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            Volatile.Write(ref _running, 0);
        }
    }
}
