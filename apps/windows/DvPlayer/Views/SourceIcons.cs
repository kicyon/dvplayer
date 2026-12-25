using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace DvPlayer.Views;

/// <summary>
/// 服务器图标：按源的种类取仓库里生成的 PNG（`scripts/make-source-icons.py`）。
/// 飞牛 / Emby / Jellyfin / Plex / 115 / 夸克用官方标志，本地 / SMB / NFS /
/// WebDAV / STRM / 自定义 / IPTV 各有一个通用标记。WPF 的 `Image Source`
/// 只认工程内资源，图标由脚本同时写进 `Assets/sources/`，csproj 里作为
/// Resource 编进程序集。
/// </summary>
internal static class SourceIcons
{
    /// <summary>飞牛影视的几种写法都归到同一张图。</summary>
    public static string Name(string kind) => kind switch
    {
        "feiniu" => "fnos",
        "cifs" => "smb",
        "fnos" or "emby" or "jellyfin" or "plex" or "custom" or "local" or "smb" or "nfs"
            or "webdav" or "p115" or "quark" or "strm" or "iptv" => kind,
        _ => "local",
    };

    /// <summary>给 `Image.Source` 用的 pack URI。</summary>
    public static string Pack(string kind) =>
        $"pack://application:,,,/Assets/sources/{Name(kind)}.png";

    public static ImageSource PackImage(string kind) =>
        new BitmapImage(new Uri(Pack(kind), UriKind.Absolute));

    public static ImageSource? FromPngBase64(string? encoded, int decodeWidth = 36)
    {
        if (string.IsNullOrWhiteSpace(encoded)) return null;
        try
        {
            var bytes = Convert.FromBase64String(encoded);
            using var stream = new MemoryStream(bytes);
            var image = new BitmapImage();
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.DecodePixelWidth = decodeWidth;
            image.StreamSource = stream;
            image.EndInit();
            image.Freeze();
            return image;
        }
        catch (Exception ex) when (ex is FormatException or IOException or NotSupportedException or ArgumentException)
        {
            return null;
        }
    }
}
