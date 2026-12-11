using System;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace DvPlayer.Services;

/// <summary>
/// v3 氛围引擎（docs/UI-DESIGN.md §6.9，和 macOS Ambient.swift 同一策略）：
/// 从首页 Hero 的底图提主体色，驱动整页渐变底——颜色跟着画面走。
///
/// 32×32 重绘取样：均值提亮 1.28 倍为主色；发灰时借最饱和的取样点；
/// 结果写进 App 级资源 AmbientWashBrush（各页 DynamicResource 自动跟）。
/// 换外观 / 主题色后 ThemeService.Changed 回调重刷（调色板整本被换掉了）。
/// </summary>
public static class AmbientTint
{
    private static Color? _primary;

    static AmbientTint()
    {
        ThemeService.Changed += () =>
            Application.Current?.Dispatcher.BeginInvoke(Refresh);
    }

    /// <summary>Hero 底图换帧时调用；null 清空回纯色底。</summary>
    public static void Apply(BitmapSource? bitmap)
    {
        _primary = bitmap is null ? null : Sample(bitmap);
        Refresh();
    }

    /// <summary>用当前主色重贴 wash 画刷（换调色板后也要走这里）。</summary>
    public static void Refresh()
    {
        if (Application.Current is not { } app) return;
        app.Resources["AmbientWashBrush"] = Build(_primary);
    }

    private static Brush Build(Color? color)
    {
        if (color is not { } c)
        {
            var empty = new SolidColorBrush(Colors.Transparent);
            empty.Freeze();
            return empty;
        }
        // 深色 16%/8% 压进黑、浅色 12%/7% 衬暖白（对齐 macOS pageGradient）。
        // 页边带的观感问题不在强度（halving 会连氛围一起砍没，走过弯路），
        // 在采样主色过亮——封顶见 Sample 末尾。
        double high = ThemeService.IsLight ? 0.12 : 0.16;
        double low = ThemeService.IsLight ? 0.07 : 0.09;
        var brush = new LinearGradientBrush
        {
            StartPoint = new Point(0, 0),
            EndPoint = new Point(0, 1),
        };
        brush.GradientStops.Add(new GradientStop(WithAlpha(c, high), 0));
        brush.GradientStops.Add(new GradientStop(WithAlpha(c, low), 0.5));
        // 深色不渐隐到透明：mac 红主色低 alpha 下仍读得出红光，Windows 的
        // 琥珀主色淡到透明后页底 / 右侧露大片中性黑，被用户点名「左边有
        // 氛围光右边全黑」（2026-12-01 第三轮）——整页恒留一层氛围底色。
        // 浅色白底没有黑区问题，保持渐隐。
        brush.GradientStops.Add(ThemeService.IsLight
            ? new GradientStop(Colors.Transparent, 1)
            : new GradientStop(WithAlpha(c, low * 0.85), 1));
        brush.Freeze();
        return brush;
    }

    private static Color WithAlpha(Color c, double alpha) =>
        Color.FromArgb((byte)(Math.Clamp(alpha, 0, 1) * 255), c.R, c.G, c.B);

    /// <summary>
    /// 32×32 重绘 + 像素均值 + 8×8 代表色。成本极低，直接在 UI 线程算。
    /// </summary>
    /// <summary>详情页氛围玻璃复用同一套采样：从图里取整形后的主色，不改全局 wash。</summary>
    public static Color? Sample(BitmapSource source)
    {
        const int side = 32;
        if (source.PixelWidth < 2 || source.PixelHeight < 2) return null;
        TransformedBitmap scaled;
        FormatConvertedBitmap converted;
        try
        {
            scaled = new TransformedBitmap(source,
                new ScaleTransform((double)side / source.PixelWidth,
                                   (double)side / source.PixelHeight));
            converted = new FormatConvertedBitmap(scaled, PixelFormats.Bgra32, null, 0);
        }
        catch (InvalidOperationException)
        {
            // 位图还没 EndInit 就会被取走：这一帧放弃，下一帧再取。
            return null;
        }

        var px = new byte[side * side * 4];
        converted.CopyPixels(px, side * 4, 0);

        double sr = 0, sg = 0, sb = 0;
        var swatches = new (double R, double G, double B)[64];
        int n = 0;
        for (int y = 0; y < side; y += 4)
        {
            for (int x = 0; x < side; x += 4)
            {
                int o = y * side * 4 + x * 4;
                // Bgra32：B=0 G=1 R=2
                double b = px[o] / 255.0, g = px[o + 1] / 255.0, r = px[o + 2] / 255.0;
                sr += r; sg += g; sb += b;
                swatches[n++] = (r, g, b);
            }
        }
        double count = n;
        var mean = (sr / count, sg / count, sb / count);

        // 主色：均值提亮 1.28 倍封顶 1；发灰（max-min 小）时借最饱和的取样点。
        var primary = (Math.Min(mean.Item1 * 1.28, 1), Math.Min(mean.Item2 * 1.28, 1),
                       Math.Min(mean.Item3 * 1.28, 1));
        double bestDelta = (Math.Max(mean.Item1, Math.Max(mean.Item2, mean.Item3))
                            - Math.Min(mean.Item1, Math.Min(mean.Item2, mean.Item3))) * 0.35;
        var accent = primary;
        foreach (var s in swatches)
        {
            double delta = Math.Max(s.R, Math.Max(s.G, s.B)) - Math.Min(s.R, Math.Min(s.G, s.B));
            if (delta > bestDelta)
            {
                bestDelta = delta;
                accent = (Math.Min(s.R * 1.05, 1), Math.Min(s.G * 1.05, 1), Math.Min(s.B * 1.05, 1));
            }
        }
        if (bestDelta > 0.10)
        {
            primary = (primary.Item1 * 0.55 + accent.Item1 * 0.45,
                       primary.Item2 * 0.55 + accent.Item2 * 0.45,
                       primary.Item3 * 0.55 + accent.Item3 * 0.45);
        }
        // 页边带的观感账（用户三轮反馈）：过亮 → 发灰「底色带」（报障1），
        // 压太暗 → hero 四周显黑框（报障2），淡到透明 → 页底大黑区（报障3）。
        // mac 红 hero 天然「低亮度大色差」怎么调都像氛围光；黄 / 白 hero
        // 通道差小，先把色差拉开（饱和度×2），亮度封顶放宽到 0.60——
        // B 通道已压到 0，亮起来也是琥珀光不会再发灰（灰的根源是三通道齐亮）。
        // mac 侧不动（用户以 mac 现状为基线）。
        double lum = 0.2126 * primary.Item1 + 0.7152 * primary.Item2
                   + 0.0722 * primary.Item3;
        double Sat(double v) => Math.Clamp(lum + (v - lum) * 2.0, 0, 1);
        primary = (Sat(primary.Item1), Sat(primary.Item2), Sat(primary.Item3));
        lum = 0.2126 * primary.Item1 + 0.7152 * primary.Item2
            + 0.0722 * primary.Item3;
        if (lum > 0.60)
        {
            double k = 0.60 / lum;
            primary = (primary.Item1 * k, primary.Item2 * k, primary.Item3 * k);
        }
        return Color.FromRgb((byte)(primary.Item1 * 255),
                             (byte)(primary.Item2 * 255),
                             (byte)(primary.Item3 * 255));
    }
}
