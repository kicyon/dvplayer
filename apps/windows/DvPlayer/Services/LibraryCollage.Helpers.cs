using System.Globalization;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace DvPlayer.Services;

internal static partial class LibraryCollage
{
    private static BitmapSource CroppedSquare(BitmapSource image, int size = 320)
    {
        var side = Math.Min(image.PixelWidth, image.PixelHeight);
        var source = new CroppedBitmap(image, new Int32Rect(
            (image.PixelWidth - side) / 2, (image.PixelHeight - side) / 2, side, side));
        source.Freeze();
        var scaled = new TransformedBitmap(source,
            new ScaleTransform((double)size / side, (double)size / side));
        scaled.Freeze();
        return scaled;
    }

    private static BitmapSource Adjusted(BitmapSource image, double brightness,
        double saturation)
    {
        if (Math.Abs(brightness - 1) < 0.001 && Math.Abs(saturation - 1) < 0.001) return image;
        var converted = new FormatConvertedBitmap(image, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);
        for (var i = 0; i < pixels.Length; i += 4)
        {
            var b = pixels[i] / 255.0;
            var g = pixels[i + 1] / 255.0;
            var r = pixels[i + 2] / 255.0;
            var luma = 0.299 * r + 0.587 * g + 0.114 * b;
            r = (luma + (r - luma) * saturation) * brightness;
            g = (luma + (g - luma) * saturation) * brightness;
            b = (luma + (b - luma) * saturation) * brightness;
            pixels[i] = (byte)Math.Clamp(b * 255, 0, 255);
            pixels[i + 1] = (byte)Math.Clamp(g * 255, 0, 255);
            pixels[i + 2] = (byte)Math.Clamp(r * 255, 0, 255);
        }
        var output = BitmapSource.Create(converted.PixelWidth, converted.PixelHeight,
            96, 96, PixelFormats.Bgra32, null, pixels, stride);
        output.Freeze();
        return output;
    }

    private static byte[] BoxBlur(byte[] source, int width, int height, int stride,
        int radius)
    {
        var output = new byte[source.Length];
        for (var y = 0; y < height; y++)
        {
            for (var x = 0; x < width; x++)
            {
                int a = 0, r = 0, g = 0, b = 0, count = 0;
                for (var yy = Math.Max(0, y - radius); yy <= Math.Min(height - 1, y + radius); yy++)
                {
                    for (var xx = Math.Max(0, x - radius);
                         xx <= Math.Min(width - 1, x + radius); xx++)
                    {
                        var offset = yy * stride + xx * 4;
                        b += source[offset];
                        g += source[offset + 1];
                        r += source[offset + 2];
                        a += source[offset + 3];
                        count++;
                    }
                }
                var target = y * stride + x * 4;
                output[target] = (byte)(b / count);
                output[target + 1] = (byte)(g / count);
                output[target + 2] = (byte)(r / count);
                output[target + 3] = (byte)(a / count);
            }
        }
        return output;
    }

    private static void Background(DrawingContext dc, Material material, int index,
        double blur, double dark)
    {
        DrawCover(dc, Blurred(material.Backdrop(index), blur),
            new Rect(0, 0, Width, Height));
        if (dark > 0) Fill(dc, new Rect(0, 0, Width, Height), new C(0, 0, 0, dark));
    }

    private readonly record struct C(double R, double G, double B, double A = 1)
    {
        public Color ToColor() => Color.FromArgb(
            (byte)Math.Clamp(A * 255, 0, 255),
            (byte)Math.Clamp(R * 255, 0, 255),
            (byte)Math.Clamp(G * 255, 0, 255),
            (byte)Math.Clamp(B * 255, 0, 255));

        public C Shade(double factor) => new(
            Math.Clamp(R * factor, 0, 1), Math.Clamp(G * factor, 0, 1),
            Math.Clamp(B * factor, 0, 1), A);

        public (double H, double S, double V) Hsv
        {
            get
            {
                var max = Math.Max(R, Math.Max(G, B));
                var min = Math.Min(R, Math.Min(G, B));
                var delta = max - min;
                double hue = 0;
                if (delta > 0)
                {
                    if (max == R) hue = ((G - B) / delta) % 6;
                    else if (max == G) hue = (B - R) / delta + 2;
                    else hue = (R - G) / delta + 4;
                    hue /= 6;
                    if (hue < 0) hue += 1;
                }
                return (hue, max == 0 ? 0 : delta / max, max);
            }
        }

        public static C FromHsv(double hue, double saturation, double value,
            double alpha = 1)
        {
            hue = (hue % 1 + 1) % 1;
            var i = (int)(hue * 6);
            var f = hue * 6 - i;
            var p = value * (1 - saturation);
            var q = value * (1 - f * saturation);
            var t = value * (1 - (1 - f) * saturation);
            return (i % 6) switch
            {
                0 => new C(value, t, p, alpha),
                1 => new C(q, value, p, alpha),
                2 => new C(p, value, t, alpha),
                3 => new C(p, q, value, alpha),
                4 => new C(t, p, value, alpha),
                _ => new C(value, p, q, alpha),
            };
        }
    }

    private static readonly C DefaultHue = new(126.0 / 255, 28.0 / 255, 32.0 / 255);

    private static bool Colorful(C color)
    {
        const double threshold = 20.0 / 255;
        if ((color.R < threshold && color.G < threshold && color.B < threshold) ||
            (color.R > 1 - threshold && color.G > 1 - threshold && color.B > 1 - threshold))
        {
            return false;
        }
        if (Math.Abs(color.R - color.G) < 10.0 / 255 &&
            Math.Abs(color.G - color.B) < 10.0 / 255 &&
            Math.Abs(color.R - color.B) < 10.0 / 255)
        {
            return false;
        }
        return true;
    }

    private static List<C> Pixels(BitmapSource image, int width, int height)
    {
        var scaled = new TransformedBitmap(image,
            new ScaleTransform((double)width / image.PixelWidth,
                (double)height / image.PixelHeight));
        var converted = new FormatConvertedBitmap(scaled, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);
        var output = new List<C>(converted.PixelWidth * converted.PixelHeight);
        for (var i = 0; i < pixels.Length; i += 4)
        {
            var (red, green, blue) = LibraryCollagePolicy.BgraToRgb(
                pixels[i], pixels[i + 1], pixels[i + 2]);
            output.Add(new C(red / 255.0, green / 255.0, blue / 255.0));
        }
        return output;
    }

    private static BitmapSource DownsampleArea(BitmapSource source, int sample)
    {
        var converted = new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
        var sourceStride = converted.PixelWidth * 4;
        var sourcePixels = new byte[sourceStride * converted.PixelHeight];
        converted.CopyPixels(sourcePixels, sourceStride, 0);
        var stride = sample * 4;
        var output = new byte[stride * sample];
        for (var y = 0; y < sample; y++)
        {
            var y0 = y * converted.PixelHeight / sample;
            var y1 = Math.Max(y0 + 1, (y + 1) * converted.PixelHeight / sample);
            for (var x = 0; x < sample; x++)
            {
                var x0 = x * converted.PixelWidth / sample;
                var x1 = Math.Max(x0 + 1, (x + 1) * converted.PixelWidth / sample);
                int a = 0, r = 0, g = 0, b = 0, count = 0;
                for (var yy = y0; yy < y1; yy++)
                {
                    for (var xx = x0; xx < x1; xx++)
                    {
                        var offset = yy * sourceStride + xx * 4;
                        b += sourcePixels[offset];
                        g += sourcePixels[offset + 1];
                        r += sourcePixels[offset + 2];
                        a += sourcePixels[offset + 3];
                        count++;
                    }
                }
                var target = y * stride + x * 4;
                output[target] = (byte)(b / count);
                output[target + 1] = (byte)(g / count);
                output[target + 2] = (byte)(r / count);
                output[target + 3] = (byte)(a / count);
            }
        }
        var result = BitmapSource.Create(sample, sample, 96, 96, PixelFormats.Bgra32,
            null, output, stride);
        result.Freeze();
        return result;
    }

    private static List<C> SquarePixels(BitmapSource image, int sample = 100)
    {
        // 与预览一致：先按 min 边长裁成正方形，再面积平均缩到 100。
        var side = Math.Min(1000, Math.Min(image.PixelWidth, image.PixelHeight));
        var square = CroppedSquare(image, side);
        var scaled = DownsampleArea(square, sample);
        var converted = new FormatConvertedBitmap(scaled, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);
        var output = new List<C>(converted.PixelWidth * converted.PixelHeight);
        for (var i = 0; i < pixels.Length; i += 4)
        {
            var (red, green, blue) = LibraryCollagePolicy.BgraToRgb(
                pixels[i], pixels[i + 1], pixels[i + 2]);
            output.Add(new C(red / 255.0, green / 255.0, blue / 255.0));
        }
        return output;
    }

    private static C AverageColor(IReadOnlyList<BitmapSource> images, int sample = 8)
    {
        double red = 0, green = 0, blue = 0;
        var count = 0;
        foreach (var image in images.Take(4))
        {
            foreach (var color in Pixels(image, sample, sample))
            {
                red += color.R;
                green += color.G;
                blue += color.B;
                count++;
            }
        }
        return count == 0 ? DefaultHue : new C(red / count, green / count, blue / count);
    }

    private static C DominantHue(IReadOnlyList<BitmapSource> images)
    {
        var hsv = AverageColor(images).Hsv;
        return C.FromHsv(hsv.H, Math.Max(hsv.S, 0.66), Math.Clamp(hsv.V, 0.38, 0.5));
    }

    private static List<C> VibrantColors(BitmapSource image, int limit = 6)
    {
        var sampled = SquarePixels(image);
        var counts = new Dictionary<int, int>();
        var order = new List<int>();
        foreach (var color in sampled)
        {
            if (!Colorful(color)) continue;
            var key = ((int)(color.R * 255) << 16) |
                      ((int)(color.G * 255) << 8) | (int)(color.B * 255);
            if (!counts.ContainsKey(key)) order.Add(key);
            counts[key] = counts.GetValueOrDefault(key) + 1;
        }
        if (order.Count == 0) return new List<C>();
        var output = new List<C>();
        var hues = new List<double>();
        foreach (var key in order.OrderByDescending(item => counts[item]).Take(limit * 4))
        {
            var baseColor = new C(((key >> 16) & 0xff) / 255.0,
                ((key >> 8) & 0xff) / 255.0, (key & 0xff) / 255.0);
            var hsv = baseColor.Hsv;
            var color = C.FromHsv(hsv.H, Math.Clamp(hsv.S, 0.2, 0.7),
                Math.Clamp(hsv.V, 0.55, 0.85));
            var degrees = hsv.H * 360;
            if (hues.All(seen => Math.Abs(seen - degrees) >= 15))
            {
                hues.Add(degrees);
                output.Add(color);
                if (output.Count >= limit) break;
            }
        }
        return output;
    }

    private sealed record TitleLayout(List<string> Lines, double Size, double Tracking);

    private static double CharWidth(string text, double size)
    {
        var formatted = new FormattedText(text, Culture, FlowDirection.LeftToRight,
            CoverTypeface, size, Brushes.White, 1.0);
        return formatted.WidthIncludingTrailingWhitespace;
    }

    private static double TextWidth(string text, double size, double tracking)
    {
        double total = 0;
        var first = true;
        foreach (var ch in text)
        {
            if (!first) total += tracking;
            total += CharWidth(ch.ToString(), size);
            first = false;
        }
        return total;
    }

    private static string Ellipsize(string text, double size, double tracking,
        double maxWidth)
    {
        if (maxWidth <= 0) return string.Empty;
        if (TextWidth(text, size, tracking) <= maxWidth) return text;
        if (TextWidth("…", size, tracking) > maxWidth) return string.Empty;
        var boundaries = StringInfo.ParseCombiningCharacters(text);
        var low = 0;
        var high = boundaries.Length;
        while (low < high)
        {
            var middle = (low + high + 1) / 2;
            var end = middle == boundaries.Length ? text.Length : boundaries[middle];
            if (TextWidth(text[..end] + "…", size, tracking) <= maxWidth) low = middle;
            else high = middle - 1;
        }
        var length = low == boundaries.Length ? text.Length : boundaries[low];
        return text[..length] + "…";
    }

    private static TitleLayout LayoutTitle(string raw, double size, double maxWidth,
        int maxLines = 2, double trackingRatio = 0.045)
    {
        var text = raw.Trim();
        var current = Math.Floor(size);
        var minimum = Math.Floor(size * 0.72);
        while (current > minimum - 1)
        {
            var tracking = current * trackingRatio;
            if (TextWidth(text, current, tracking) <= maxWidth)
                return new TitleLayout(new List<string> { text }, current, tracking);
            if (maxLines >= 2)
            {
                var candidates = new List<(string First, string Second)>();
                foreach (var separator in new[] { "·", " · ", "／", "/", " " })
                {
                    var index = text.IndexOf(separator, StringComparison.Ordinal);
                    if (index <= 0) continue;
                    if (separator == "·")
                        candidates.Add((text[..(index + 1)].Trim(), text[(index + 1)..].Trim()));
                    else
                        candidates.Add((text[..index].Trim(),
                            text[(index + separator.Length)..].Trim()));
                }
                var middle = text.Length / 2;
                if (middle > 0 && middle < text.Length)
                    candidates.Add((text[..middle], text[middle..]));
                foreach (var (first, second) in candidates)
                {
                    if (first.Length == 0 || second.Length == 0) continue;
                    if (TextWidth(first, current, tracking) <= maxWidth &&
                        TextWidth(second, current, tracking) <= maxWidth)
                    {
                        return new TitleLayout(new List<string> { first, second }, current,
                            tracking);
                    }
                }
            }
            current -= 2;
        }

        var fallbackSize = Math.Floor(size * 0.72);
        var fallbackTracking = fallbackSize * trackingRatio;
        var half = text.Length / 2;
        if (maxLines >= 2 && half > 0 && half < text.Length)
        {
            return new TitleLayout(new List<string>
            {
                Ellipsize(text[..half], fallbackSize, fallbackTracking, maxWidth),
                Ellipsize(text[half..], fallbackSize, fallbackTracking, maxWidth),
            }, fallbackSize, fallbackTracking);
        }
        return new TitleLayout(new List<string>
        {
            Ellipsize(text, fallbackSize, fallbackTracking, maxWidth),
        }, fallbackSize, fallbackTracking);
    }

    private static void DrawTitle(DrawingContext dc, string text, double x, double yTop,
        double size, double maxWidth, string anchor = "bottom", string align = "left",
        Color? color = null, bool shadow = true, int maxLines = 2)
    {
        var layout = LayoutTitle(text, size, maxWidth, maxLines);
        var lineHeight = layout.Size * 1.18;
        var count = layout.Lines.Count;
        var centers = new double[count];
        for (var index = 0; index < count; index++)
        {
            centers[index] = anchor switch
            {
                "top" => yTop + lineHeight * 0.5 + index * lineHeight,
                "center" => yTop + (index - (count - 1) / 2.0) * lineHeight,
                _ => yTop - lineHeight * (count - 0.5) + index * lineHeight,
            };
        }

        var main = color ?? Colors.White;
        for (var index = 0; index < count; index++)
        {
            var line = layout.Lines[index];
            var width = TextWidth(line, layout.Size, layout.Tracking);
            var startX = align switch
            {
                "center" => x - width / 2,
                "right" => x - width,
                _ => x,
            };
            var probe = new FormattedText(line, Culture, FlowDirection.LeftToRight,
                CoverTypeface, layout.Size, Brushes.White, 1.0);
            var top = centers[index] - probe.Height / 2;
            var cursor = startX;
            foreach (var ch in line)
            {
                var charText = ch.ToString();
                if (shadow)
                {
                    var shadowBrush = new SolidColorBrush(Color.FromArgb(160, 0, 0, 0));
                    shadowBrush.Freeze();
                    var shadowText = new FormattedText(charText, Culture,
                        FlowDirection.LeftToRight, CoverTypeface, layout.Size,
                        shadowBrush, 1.0);
                    dc.DrawText(shadowText, new Point(cursor + 0.5, top + 1.2));
                }
                var brush = new SolidColorBrush(main);
                brush.Freeze();
                var formatted = new FormattedText(charText, Culture,
                    FlowDirection.LeftToRight, CoverTypeface, layout.Size, brush, 1.0);
                dc.DrawText(formatted, new Point(cursor, top));
                cursor += CharWidth(charText, layout.Size) + layout.Tracking;
            }
        }
    }

    private static void DrawDefaultTitle(DrawingContext dc, string text, bool scrim = true,
        double? maxWidth = null, double scrimAlpha = 228.0 / 255)
    {
        if (scrim) TitleScrim(dc, alpha: scrimAlpha);
        DrawTitle(dc, text, TitleLeft, TitleBottom, TitleSize, maxWidth ?? Width * 0.46);
    }

    private static void DrawTopTitle(DrawingContext dc, string text)
    {
        TopScrim(dc);
        DrawTitle(dc, text, TitleLeft, TitleTop, TitleSize, Width * 0.46, "top");
    }

    private static void DrawPanelTitle(DrawingContext dc, string text)
    {
        DrawTitle(dc, text, TitleLeft, Height * 0.5, TitleSize, Width * 0.38, "center");
    }
}
