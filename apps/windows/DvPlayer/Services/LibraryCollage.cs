using System.Globalization;
using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace DvPlayer.Services;

/// <summary>
/// 自动库封面：两种构图，共用同一套「标题画进图里」的规矩。
///
/// - <c>slice</c> 斜切海报墙：左侧整块主色板（右边缘是斜线），右侧一墙
///   带圆角和投影的竖版海报斜着叠上去，背景是压暗加模糊的海报。
/// - <c>tilt</c> 斜铺海报墙：整墙海报斜铺满、整体压暗，库名压左下角。
///
/// 两种都用 <c>DouyinSansBold</c>（抖音美好体，OFL）；字体文件随程序集发布，
/// 找不到就退回微软雅黑，不因为字体缺失把整张封面丢掉。
/// </summary>
internal static class LibraryCollage
{
    /// <summary>合集卡画布:与「继续观看」卡同宽(300),2:1。与 core 的 layout.rs 一致。</summary>
    private const double Width = 300;
    private const double Height = 150;
    private const double RenderScale = 2;
    private const double CornerRadius = 12;

    /// <summary>库名字号只跟卡高走,绝不随字数变化(同 mac)。</summary>
    private const double TitleSizeRatio = 0.19;
    private const double TitleLeftRatio = 0.055;
    private const double TitleMaxWidthRatio = 0.44;

    private static readonly Lazy<FontFamily> CoverFont = new(LoadCoverFont);

    private const int CacheLimit = 32;
    private static readonly Dictionary<string, (BitmapSource Image, DateTime Created)> Cache = new();
    private static readonly LinkedList<string> Order = new();

    public static BitmapSource? Cached(string key)
    {
        if (!Cache.TryGetValue(key, out var entry)) return null;
        if (DateTime.UtcNow - entry.Created > TimeSpan.FromMinutes(10))
        {
            Cache.Remove(key);
            Order.Remove(key);
            return null;
        }
        Order.Remove(key);
        Order.AddLast(key);
        return entry.Image;
    }

    public static void Remember(string key, BitmapSource image)
    {
        Cache[key] = (image, DateTime.UtcNow);
        Order.Remove(key);
        Order.AddLast(key);
        while (Order.Count > CacheLimit)
        {
            Cache.Remove(Order.First!.Value);
            Order.RemoveFirst();
        }
    }

    public static BitmapSource? Compose(
        IReadOnlyList<BitmapSource> images, string title, string? style)
    {
        if (images.Count == 0 || images.Any(image => image.PixelWidth <= 0 || image.PixelHeight <= 0))
        {
            return null;
        }

        var visual = new DrawingVisual();
        RenderOptions.SetBitmapScalingMode(visual, BitmapScalingMode.HighQuality);
        using (var dc = visual.RenderOpen())
        {
            dc.PushClip(new RectangleGeometry(new Rect(0, 0, Width, Height),
                CornerRadius, CornerRadius));
            if (string.Equals(style, LibraryCollageOptions.Tilt, StringComparison.OrdinalIgnoreCase))
            {
                DrawTilt(dc, images, title);
            }
            else
            {
                DrawSlice(dc, images, title);
            }

            dc.Pop();
        }

        var bitmap = new RenderTargetBitmap(
            (int)(Width * RenderScale), (int)(Height * RenderScale),
            96 * RenderScale, 96 * RenderScale, PixelFormats.Pbgra32);
        bitmap.Render(visual);
        bitmap.Freeze();
        return bitmap;
    }

    // —— 斜切海报墙 ——

    private static void DrawSlice(DrawingContext dc, IReadOnlyList<BitmapSource> images, string title)
    {
        var hue = DominantColor(images);

        // 整块画布先铺一层主色的竖向渐变：上亮下暗，保证不会露出黑底。
        var baseBrush = new LinearGradientBrush(
            Shade(hue, 1.06), Shade(hue, 0.62), 90);
        baseBrush.Freeze();
        dc.DrawRectangle(baseBrush, null, new Rect(0, 0, Width, Height));

        // 右侧底图：拿第一张海报压到几十像素再放大，等于一次便宜的模糊。
        DrawBlurredBackdrop(dc, images[0], 0.10);
        dc.DrawRectangle(new SolidColorBrush(WithAlpha(hue, 0.42)), null,
            new Rect(0, 0, Width, Height));

        // 海报墙先画，色板盖在上面，那一刀才看得见；反过来海报会糊满整张卡。
        DrawSliceWall(dc, images);

        // 左侧主色板：右边缘从上到下向内收，就是「斜切」的那一刀。
        var edgeTop = Width * 0.475;
        var edgeBottom = Width * 0.425;
        var band = new StreamGeometry();
        using (var ctx = band.Open())
        {
            ctx.BeginFigure(new Point(0, 0), true, true);
            ctx.LineTo(new Point(edgeTop, 0), true, false);
            ctx.LineTo(new Point(edgeBottom, Height), true, false);
            ctx.LineTo(new Point(0, Height), true, false);
        }

        band.Freeze();
        var bandBrush = new LinearGradientBrush(
            Shade(hue, 0.98), Shade(hue, 0.55), new Point(0, 0), new Point(1, 0));
        bandBrush.Freeze();
        dc.DrawGeometry(bandBrush, null, band);

        // 斜边做成一条软过渡，免得像用剪刀裁出来的硬边。
        var soft = new LinearGradientBrush(
            WithAlpha(hue, 0.92), WithAlpha(hue, 0), new Point(0, 0), new Point(1, 0));
        soft.Freeze();
        var pen = new Pen(soft, Width * 0.10);
        dc.DrawLine(pen, new Point(edgeTop - Width * 0.045, -Height * 0.08),
            new Point(edgeBottom - Width * 0.045, Height * 1.08));

        // 左侧再压一点暗，让白字在任何海报上都立得住。
        var veil = new LinearGradientBrush(
            Color.FromArgb(92, 0, 0, 0), Color.FromArgb(0, 0, 0, 0),
            new Point(0, 0), new Point(1, 0));
        veil.Freeze();
        dc.DrawRectangle(veil, null, new Rect(0, 0, Width * 0.5, Height));

        var bottom = new LinearGradientBrush(
            Color.FromArgb(0, 0, 0, 0), Color.FromArgb(96, 0, 0, 0), 90);
        bottom.Freeze();
        dc.DrawRectangle(bottom, null, new Rect(0, Height * 0.62, Width, Height * 0.38));

        // 海报墙整体再压一层：参考图里海报是往后退的，标题才是主角。
        var vignette = new LinearGradientBrush(
            Color.FromArgb(0, 0, 0, 0), Color.FromArgb(76, 0, 0, 0),
            new Point(0.18, 0), new Point(1, 0));
        vignette.Freeze();
        dc.DrawRectangle(vignette, null, new Rect(0, 0, Width, Height));

        DrawSliceTitle(dc, title);
    }

    private static void DrawSliceWall(DrawingContext dc, IReadOnlyList<BitmapSource> images)
    {
        const double tilt = -9;
        var posterHeight = Height * 0.52;
        var posterWidth = posterHeight * 2.0 / 3.0;
        var gap = posterHeight * 0.10;
        var stepX = posterWidth + gap;
        var stepY = posterHeight + gap;

        dc.PushTransform(new RotateTransform(tilt, Width / 2, Height / 2));

        // 从左边 0.22W 铺到右边界再多一列：旋转完四角也不露底。
        var columns = (int)Math.Ceiling(Width * 0.92 / stepX) + 2;
        var rows = (int)Math.Ceiling(Height * 1.25 / stepY) + 2;
        // 每一列上下错开，墙看起来是斜着落下来的，而不是对齐的表格。
        var drift = new[] { 0.18, 0.02, 0.11, -0.03, 0.09, -0.05 };

        for (var column = 0; column < columns; column++)
        {
            var x = Width * 0.33 + column * stepX;
            var offset = drift[column % drift.Length] * Height;
            for (var row = 0; row < rows; row++)
            {
                var y = -Height * 0.30 + row * stepY + offset;
                var image = images[(column * 3 + row) % images.Count];
                var wobble = ((column * 5 + row * 3) % 5 - 2) * 0.9;

                dc.PushTransform(new RotateTransform(wobble, x + posterWidth / 2, y + posterHeight / 2));
                var rect = new Rect(x, y, posterWidth, posterHeight);
                var radius = posterHeight * 0.055;

                dc.DrawRoundedRectangle(
                    new SolidColorBrush(Color.FromArgb(90, 0, 0, 0)), null,
                    new Rect(x, y + posterHeight * 0.035, posterWidth, posterHeight),
                    radius, radius);
                dc.PushClip(new RectangleGeometry(rect, radius, radius));
                DrawCover(dc, image, rect);
                dc.Pop();
                // 发丝描边：卡片之间有条细亮边，叠在一起才分得清层次。
                dc.DrawRoundedRectangle(null,
                    new Pen(new SolidColorBrush(Color.FromArgb(46, 255, 255, 255)), 0.7),
                    rect, radius, radius);
                dc.Pop();
            }
        }

        dc.Pop();
    }

    private static void DrawSliceTitle(DrawingContext dc, string title)
    {
        var text = string.IsNullOrWhiteSpace(title) ? "媒体库" : title.Trim();
        // 一行、字号只跟卡高走:所有卡片一样大,不随字数变。
        // 放不下才按字符边界省略--名字再长也不会变成「一个字加省略号」。
        var size = Height * TitleSizeRatio;
        var maxWidth = Width * TitleMaxWidthRatio;
        var shown = LibraryCollagePolicy.Ellipsize(text, maxWidth,
            value => BuildText(value, size).WidthIncludingTrailingWhitespace);

        var main = BuildText(shown, size);
        var shadow = BuildText(shown, size, Color.FromArgb(150, 0, 0, 0));
        var x = Width * TitleLeftRatio;
        var y = (Height - main.Height) * 0.5;
        dc.DrawText(shadow, new Point(x + 0.9, y + size * 0.06));
        dc.DrawText(main, new Point(x, y));
    }

    // —— 斜铺海报墙（原来是唯一的一种，保持不动，只换字体）——

    private static void DrawTilt(DrawingContext dc, IReadOnlyList<BitmapSource> images, string title)
    {
        dc.DrawRectangle(new SolidColorBrush(Color.FromRgb(12, 12, 16)), null,
            new Rect(0, 0, Width, Height));

        const double tilt = -12;
        const double posterAspect = 2.0 / 3.0;
        var radians = Math.Abs(tilt) * Math.PI / 180.0;
        var coverWidth = Width * Math.Cos(radians) + Height * Math.Sin(radians);
        var coverHeight = Width * Math.Sin(radians) + Height * Math.Cos(radians);

        var posterHeight = Height * 0.5;
        var posterWidth = posterHeight * posterAspect;
        var gap = posterHeight * 0.09;
        var stepX = posterWidth + gap;
        var stepY = posterHeight + gap;
        var columns = (int)Math.Ceiling((coverWidth + gap) / stepX) + 1;
        var rows = (int)Math.Ceiling((coverHeight + gap) / stepY);
        var totalWidth = columns * stepX - gap;
        var totalHeight = rows * stepY - gap;

        dc.PushTransform(new RotateTransform(tilt, Width / 2, Height / 2));
        for (var row = 0; row < rows; row++)
        {
            var shift = row % 2 == 1 ? -stepX / 2 : 0;
            for (var column = 0; column < columns; column++)
            {
                var image = images[(column + row * 3) % images.Count];
                var x = Width / 2 - totalWidth / 2 + column * stepX + shift;
                var y = Height / 2 - totalHeight / 2 + row * stepY;
                dc.PushClip(new RectangleGeometry(new Rect(x, y, posterWidth, posterHeight), 4, 4));
                DrawCover(dc, image, new Rect(x, y, posterWidth, posterHeight));
                dc.Pop();
            }
        }

        dc.Pop();

        dc.DrawRectangle(new SolidColorBrush(Color.FromArgb(110, 6, 6, 10)), null,
            new Rect(0, 0, Width, Height));

        var left = new LinearGradientBrush(
            Color.FromArgb(122, 4, 4, 8), Color.FromArgb(0, 4, 4, 8), 0);
        left.Freeze();
        dc.DrawRectangle(left, null, new Rect(0, 0, Width * 0.46, Height));

        var bottom = new LinearGradientBrush(
            Color.FromArgb(0, 0, 0, 0), Color.FromArgb(198, 0, 0, 0), 90);
        bottom.Freeze();
        dc.DrawRectangle(bottom, null, new Rect(0, Height * 0.55, Width, Height * 0.45));

        var text = string.IsNullOrWhiteSpace(title) ? "媒体库" : title.Trim();
        var size = Height * 0.17;
        var maxWidth = Width * 0.82;

        var shadowText = BuildText(text, size, Color.FromArgb(170, 0, 0, 0), maxWidth);
        var main = BuildText(text, size, Colors.White, maxWidth);
        var sx = Width * 0.062;
        var sy = Height - main.Height - Height * 0.078;
        dc.DrawText(shadowText, new Point(sx + 1.2, sy + 1.8));
        dc.DrawText(main, new Point(sx, sy));
    }

    // —— 共用 ——

    /// <summary>把海报压到很小再铺满：便宜、稳定的背景虚化。</summary>
    private static void DrawBlurredBackdrop(DrawingContext dc, BitmapSource image, double darken)
    {
        var scale = 56.0 / Math.Max(1, image.PixelWidth);
        var small = new TransformedBitmap(image, new ScaleTransform(scale, scale));
        small.Freeze();

        var target = Math.Max(Width, Height) * 1.16;
        var drawWidth = target * (image.PixelWidth / (double)image.PixelHeight);
        var drawHeight = target;
        if (drawWidth < Width * 1.16)
        {
            drawWidth = Width * 1.16;
            drawHeight = drawWidth * (image.PixelHeight / (double)image.PixelWidth);
        }

        dc.DrawImage(small, new Rect(
            (Width - drawWidth) / 2, (Height - drawHeight) / 2, drawWidth, drawHeight));
        dc.DrawRectangle(new SolidColorBrush(Color.FromArgb((byte)(darken * 255), 0, 0, 0)), null,
            new Rect(0, 0, Width, Height));
    }

    private static FormattedText BuildText(string text, double size, Color? color = null,
        double maxWidth = double.PositiveInfinity)
    {
        var formatted = new FormattedText(text, CultureInfo.CurrentUICulture,
            FlowDirection.LeftToRight,
            new Typeface(CoverFont.Value, FontStyles.Normal, FontWeights.Bold,
                FontStretches.Normal),
            size, new SolidColorBrush(color ?? Colors.White), 1.0)
        {
            MaxLineCount = 1,
            Trimming = TextTrimming.CharacterEllipsis,
        };
        // FormattedText 不接受 ∞ 作为段落宽度：只有真的要限制行宽时才设。
        if (!double.IsInfinity(maxWidth))
        {
            formatted.MaxTextWidth = maxWidth;
        }

        return formatted;
    }

    private static void DrawCover(DrawingContext dc, ImageSource image, Rect rect)
    {
        var scale = Math.Max(rect.Width / image.Width, rect.Height / image.Height);
        var drawWidth = image.Width * scale;
        var drawHeight = image.Height * scale;
        dc.DrawImage(image, new Rect(
            rect.X + (rect.Width - drawWidth) / 2,
            rect.Y + (rect.Height - drawHeight) / 2,
            drawWidth,
            drawHeight));
    }

    /// <summary>海报主色：取几张缩到 8×8 平均，饱和度不够就提上去，够艳才像封面。</summary>
    private static Color DominantColor(IReadOnlyList<BitmapSource> images)
    {
        double red = 0, green = 0, blue = 0;
        var count = 0;
        foreach (var image in images.Take(4))
        {
            try
            {
                var scale = new ScaleTransform(8.0 / image.PixelWidth, 8.0 / image.PixelHeight);
                var small = new TransformedBitmap(image, scale);
                var converted = new FormatConvertedBitmap(small, PixelFormats.Bgra32, null, 0);
                var stride = converted.PixelWidth * 4;
                var pixels = new byte[stride * converted.PixelHeight];
                converted.CopyPixels(pixels, stride, 0);
                for (var i = 0; i < pixels.Length; i += 4)
                {
                    blue += pixels[i];
                    green += pixels[i + 1];
                    red += pixels[i + 2];
                    count++;
                }
            }
            catch (Exception)
            {
                // 个别海报格式怪就跳过，主色少一张不影响。
            }
        }

        if (count == 0)
        {
            return Color.FromRgb(126, 28, 32);
        }

        var color = RgbToHsl((byte)(red / count), (byte)(green / count), (byte)(blue / count));
        var hue = color.H;
        var saturation = Math.Max(color.S, 0.66);
        var lightness = Math.Clamp(color.L < 0.35 ? 0.46 : color.L, 0.38, 0.5);
        return HslToColor(hue, saturation, lightness);
    }

    private static Color WithAlpha(Color color, double alpha) =>
        Color.FromArgb((byte)Math.Clamp(alpha * 255, 0, 255), color.R, color.G, color.B);

    private static Color Shade(Color color, double factor)
    {
        return Color.FromRgb(
            (byte)Math.Clamp(color.R * factor, 0, 255),
            (byte)Math.Clamp(color.G * factor, 0, 255),
            (byte)Math.Clamp(color.B * factor, 0, 255));
    }

    private static Color HslToColor(double h, double s, double l)
    {
        double r, g, b;
        if (s <= 0)
        {
            r = g = b = l;
        }
        else
        {
            var q = l < 0.5 ? l * (1 + s) : l + s - l * s;
            var p = 2 * l - q;
            r = HueToRgb(p, q, h + 1.0 / 3);
            g = HueToRgb(p, q, h);
            b = HueToRgb(p, q, h - 1.0 / 3);
        }

        return Color.FromRgb((byte)(r * 255), (byte)(g * 255), (byte)(b * 255));
    }

    private static double HueToRgb(double p, double q, double t)
    {
        if (t < 0) t += 1;
        if (t > 1) t -= 1;
        if (t < 1.0 / 6) return p + (q - p) * 6 * t;
        if (t < 1.0 / 2) return q;
        if (t < 2.0 / 3) return p + (q - p) * (2.0 / 3 - t) * 6;
        return p;
    }

    private static (double H, double S, double L) RgbToHsl(byte r, byte g, byte b)
    {
        var rd = r / 255.0;
        var gd = g / 255.0;
        var bd = b / 255.0;
        var max = Math.Max(rd, Math.Max(gd, bd));
        var min = Math.Min(rd, Math.Min(gd, bd));
        var l = (max + min) / 2;
        if (Math.Abs(max - min) < 0.0001)
        {
            return (0, 0, l);
        }

        var d = max - min;
        var s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
        double h;
        if (max == rd)
        {
            h = (gd - bd) / d + (gd < bd ? 6 : 0);
        }
        else if (max == gd)
        {
            h = (bd - rd) / d + 2;
        }
        else
        {
            h = (rd - gd) / d + 4;
        }

        return (h / 6, s, l);
    }

    /// <summary>
    /// 字体取「随包发布」的那份；取不到就退回雅黑，绝不让封面生成失败。
    /// 用文件路径而不是 pack URI：FontFamily 的 baseUri + `./#Family` 是
    /// WPF 唯一稳定支持「没装进系统也能用」的写法。
    /// </summary>
    private static FontFamily LoadCoverFont()
    {
        try
        {
            var path = Path.Combine(AppContext.BaseDirectory,
                "Assets", "Fonts", "DouyinSansBold.ttf");
            if (File.Exists(path))
            {
                return new FontFamily(new Uri(Path.GetDirectoryName(path)! + Path.DirectorySeparatorChar), "./#DouyinSans");
            }
        }
        catch (Exception)
        {
            // 落回系统字体。
        }

        return new FontFamily("Microsoft YaHei UI, Segoe UI");
    }
}
