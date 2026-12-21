using System.IO;
using System.Text.Json;
using DvPlayer.Services;

namespace DvPlayer.Services;

/// <summary>
/// P3 图片对象的按需缓存：只在界面确实要显示某张图片时调用，
/// 由核心解密远端对象并写入本地 LRU 缓存，返回本地文件路径。
/// </summary>
internal static class SyncObjectCache
{
    private static readonly object Gate = new();
    private static readonly Dictionary<string, Task<string?>> Pending = new();

    internal static readonly JsonSerializerOptions Json = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull,
    };

    /// <summary>上传低优先级图片对象队列；失败不影响主同步结果。</summary>
    private static bool AllowHttp(AppSettings settings) =>
        settings.SyncAllowHttp ?? (settings.SyncRemoteUrl ?? "").StartsWith("http://", StringComparison.OrdinalIgnoreCase);

    internal readonly record struct FlushResult(int Uploaded, int Dropped);

    internal static Task<FlushResult> FlushAsync()
    {
        var settings = AppServices.Instance.Settings;
        if (string.IsNullOrWhiteSpace(settings.SyncRemoteUrl) ||
            (settings.SyncPassphrase ?? "").Length < 8)
        {
            return Task.FromResult(new FlushResult(0, 0));
        }
        return Task.Run(() =>
        {
            try
            {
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
                    passphrase = settings.SyncPassphrase ?? "",
                    maxItems = 16,
                }, Json);
                var raw = MediaCore.SyncCall("v2.object.flush", payload);
                using var doc = JsonDocument.Parse(raw);
                var root = doc.RootElement;
                if (!root.TryGetProperty("ok", out var ok) || ok.ValueKind != JsonValueKind.True)
                    return new FlushResult(0, 0);
                if (!root.TryGetProperty("data", out var data)) return new FlushResult(0, 0);
                var uploaded = data.TryGetProperty("uploaded", out var uploadedNode)
                    ? uploadedNode.GetInt32()
                    : 0;
                var dropped = data.TryGetProperty("dropped", out var droppedNode)
                    ? droppedNode.GetInt32()
                    : 0;
                return new FlushResult(uploaded, dropped);
            }
            catch
            {
                return new FlushResult(0, 0);
            }
        });
    }

    internal static Task<string?> FetchAsync(string objectId)
    {
        if (string.IsNullOrWhiteSpace(objectId)) return Task.FromResult<string?>(null);
        lock (Gate)
        {
            if (Pending.TryGetValue(objectId, out var running)) return running;
            var task = Task.Run(() => Fetch(objectId));
            Pending[objectId] = task;
            return task.ContinueWith(t =>
            {
                lock (Gate) Pending.Remove(objectId);
                return t.Result;
            });
        }
    }

    private static string? Fetch(string objectId)
    {
        var settings = AppServices.Instance.Settings;
        if (string.IsNullOrWhiteSpace(settings.SyncRemoteUrl) ||
            (settings.SyncPassphrase ?? "").Length < 8)
        {
            return null;
        }
        var dir = Path.GetDirectoryName(AppSettings.FilePath) ?? "";
        var payload = JsonSerializer.Serialize(new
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
            objectId,
        }, Json);
        try
        {
            var raw = MediaCore.SyncCall("v2.object.cache", payload);
            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            if (!root.TryGetProperty("ok", out var ok) || ok.ValueKind != JsonValueKind.True)
                return null;
            if (!root.TryGetProperty("data", out var data) ||
                !data.TryGetProperty("path", out var path) ||
                path.ValueKind != JsonValueKind.String)
                return null;
            var local = path.GetString();
            return !string.IsNullOrEmpty(local) && File.Exists(local) ? local : null;
        }
        catch
        {
            return null;
        }
    }
}
