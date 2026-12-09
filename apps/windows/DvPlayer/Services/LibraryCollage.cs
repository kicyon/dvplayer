using System.Globalization;
using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace DvPlayer.Services;

/// <summary>
/// 17 款媒体库封面。布局参数按 1600x800 预览等比缩到 300x150 逻辑画布，
/// 输出 600x300；算法来源与许可证见仓库根 THIRD-PARTY-NOTICES.md。
/// </summary>
internal static partial class LibraryCollage
{
    private const double Width = 300;
    private const double Height = 150;
    private const double K = 0.1875;
    private const double TitleSize = Height * 0.12;
    private const double TitleLeft = Width * 0.05;
    private const double TitleBottom = Height * 0.93;
    private const double TitleTop = Height * 0.055;

    private static readonly Lazy<FontFamily> CoverFont = new(LoadCoverFont);
    private static readonly Typeface CoverTypeface =
        new(CoverFont.Value, FontStyles.Normal, FontWeights.Normal, FontStretches.Normal);
    private static readonly CultureInfo Culture = CultureInfo.CurrentUICulture;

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

    private sealed class Material
    {
        public required IReadOnlyList<BitmapSource> Posters { get; init; }
        public required IReadOnlyList<BitmapSource> Backdrops { get; init; }
        public bool IsEmpty => Posters.Count == 0 && Backdrops.Count == 0;

        public BitmapSource Poster(int index)
        {
            var list = Posters.Count == 0 ? Backdrops : Posters;
            return list[((index % list.Count) + list.Count) % list.Count];
        }

        public BitmapSource Backdrop(int index)
        {
            var list = Backdrops.Count == 0 ? Posters : Backdrops;
            return list[((index % list.Count) + list.Count) % list.Count];
        }
    }

    public static BitmapSource? Compose(
        IReadOnlyList<BitmapSource> posters, IReadOnlyList<BitmapSource> backdrops,
        string title, string? style)
    {
        var material = new Material { Posters = posters, Backdrops = backdrops };
        if (material.IsEmpty) return null;
        if (posters.Any(image => image.PixelWidth <= 0 || image.PixelHeight <= 0) ||
            backdrops.Any(image => image.PixelWidth <= 0 || image.PixelHeight <= 0))
        {
            return null;
        }

        var shown = string.IsNullOrWhiteSpace(title) ? "媒体库" : title.Trim();
        var visual = new DrawingVisual();
        RenderOptions.SetBitmapScalingMode(visual, BitmapScalingMode.HighQuality);
        using (var dc = visual.RenderOpen())
        {
            dc.PushClip(new RectangleGeometry(new Rect(0, 0, Width, Height), 12, 12));
            switch (style)
            {
                case LibraryCollageOptions.Slice: DrawSlice(dc, material, shown); break;
                case LibraryCollageOptions.Tilt: DrawTilt(dc, material, shown, lighten: true); break;
                case LibraryCollageOptions.CinemaGallery: DrawCinemaGallery(dc, material, shown); break;
                case LibraryCollageOptions.DiagonalHero: DrawDiagonalHero(dc, material, shown); break;
                case LibraryCollageOptions.AuroraFan: DrawAuroraFan(dc, material, shown); break;
                case LibraryCollageOptions.CinemaSlash: DrawCinemaSlash(dc, material, shown); break;
                case LibraryCollageOptions.EditorialCinema: DrawEditorial(dc, material, shown); break;
                case LibraryCollageOptions.InfinityWall: DrawInfinityWall(dc, material, shown); break;
                case LibraryCollageOptions.VintageFilm: DrawVintageFilm(dc, material, shown); break;
                case LibraryCollageOptions.MirrorCinema: DrawMirrorCinema(dc, material, shown); break;
                case LibraryCollageOptions.TripleScreen: DrawTripleScreen(dc, material, shown); break;
                case LibraryCollageOptions.MemoryAlbum: DrawMemoryAlbum(dc, material, shown); break;
                case LibraryCollageOptions.ComicPanels: DrawComicPanels(dc, material, shown); break;
                case LibraryCollageOptions.CollectorStack: DrawCollectorStack(dc, material, shown); break;
                case LibraryCollageOptions.HexaMosaic: DrawHexaMosaic(dc, material, shown); break;
                case LibraryCollageOptions.OrbitCinema: DrawOrbitCinema(dc, material, shown); break;
                case LibraryCollageOptions.IsometricGrid: DrawIsometricGrid(dc, material, shown); break;
                default: DrawSlice(dc, material, shown); break;
            }
            dc.Pop();
        }

        var bitmap = new RenderTargetBitmap(
            (int)(Width * 2), (int)(Height * 2), 192, 192, PixelFormats.Pbgra32);
        bitmap.Render(visual);
        bitmap.Freeze();
        return bitmap;
    }

    // ---------------------------------------------------------------- 基础绘制

    private static void Fill(DrawingContext dc, Rect rect, C color)
    {
        var brush = new SolidColorBrush(color.ToColor());
        brush.Freeze();
        dc.DrawRectangle(brush, null, rect);
    }

    private static void Clip(DrawingContext dc, Rect rect, double radius)
    {
        dc.PushClip(radius > 0
            ? new RectangleGeometry(rect, radius, radius)
            : new RectangleGeometry(rect));
    }

    private static Rect CoverRect(BitmapSource image, Rect rect)
    {
        var factor = Math.Max(rect.Width / image.PixelWidth, rect.Height / image.PixelHeight);
        var width = image.PixelWidth * factor;
        var height = image.PixelHeight * factor;
        return new Rect(rect.X + (rect.Width - width) / 2, rect.Y + (rect.Height - height) / 2,
            width, height);
    }

    private static void DrawCover(DrawingContext dc, BitmapSource image, Rect rect,
        double radius = 0)
    {
        if (rect.Width <= 0 || rect.Height <= 0) return;
        Clip(dc, rect, radius);
        dc.DrawImage(image, CoverRect(image, rect));
        dc.Pop();
    }

    private static void DrawCoverPath(DrawingContext dc, BitmapSource image, Rect rect,
        Geometry clip)
    {
        dc.PushClip(clip);
        dc.DrawImage(image, CoverRect(image, rect));
        dc.Pop();
    }

    private static void DrawShadow(DrawingContext dc, Rect rect, double dx, double dy,
        double blur, double opacity)
    {
        var shadow = new Rect(rect.X + dx - blur, rect.Y + dy - blur,
            rect.Width + blur * 2, rect.Height + blur * 2);
        var brush = new RadialGradientBrush
        {
            GradientOrigin = new Point(0.5, 0.5),
            Center = new Point(0.5, 0.5),
            RadiusX = 0.5,
            RadiusY = 0.5,
        };
        brush.GradientStops.Add(new GradientStop(Color.FromArgb(
            (byte)Math.Clamp(opacity * 255, 0, 255), 0, 0, 0), 0));
        brush.GradientStops.Add(new GradientStop(Color.FromArgb(0, 0, 0, 0), 1));
        brush.Freeze();
        dc.DrawRectangle(brush, null, shadow);
    }

    private static void VerticalGradient(DrawingContext dc, Rect rect, C top, C bottom)
    {
        var brush = new LinearGradientBrush(top.ToColor(), bottom.ToColor(),
            new Point(0, 0), new Point(0, 1));
        brush.Freeze();
        dc.DrawRectangle(brush, null, rect);
    }

    private static void HorizontalGradient(DrawingContext dc, Rect rect, C left, C right)
    {
        var brush = new LinearGradientBrush(left.ToColor(), right.ToColor(),
            new Point(0, 0), new Point(1, 0));
        brush.Freeze();
        dc.DrawRectangle(brush, null, rect);
    }

    private static void Mask(DrawingContext dc, Rect rect, int columns, int rows,
        Func<double, double, double> alpha)
    {
        var w = Math.Max(2, columns);
        var h = Math.Max(2, rows);
        var stride = w * 4;
        var data = new byte[stride * h];
        for (var row = 0; row < h; row++)
        {
            for (var column = 0; column < w; column++)
            {
                var value = (byte)Math.Clamp(
                    alpha((double)column / (w - 1), (double)row / (h - 1)) * 255, 0, 255);
                var offset = row * stride + column * 4;
                data[offset] = 0;
                data[offset + 1] = 0;
                data[offset + 2] = 0;
                data[offset + 3] = value;
            }
        }
        var bitmap = BitmapSource.Create(w, h, 96, 96, PixelFormats.Bgra32, null, data, stride);
        bitmap.Freeze();
        dc.DrawImage(bitmap, rect);
    }

    private static void TitleScrim(DrawingContext dc, double widthRatio = 0.62,
        double heightRatio = 0.36, double alpha = 228.0 / 255)
    {
        var w = Width * widthRatio;
        var h = Height * heightRatio;
        Mask(dc, new Rect(0, Height - h, w, h), 48, 24, (x, y) =>
        {
            var fx = Math.Pow(Math.Clamp(1 - x / 0.94, 0, 1), 0.55);
            var fy = Math.Pow(Math.Clamp(y + 0.12, 0, 1), 0.85);
            return fx * fy * alpha;
        });
    }

    private static void TopScrim(DrawingContext dc)
    {
        var w = Width * 0.58;
        var h = Height * 0.28;
        Mask(dc, new Rect(0, 0, w, h), 48, 24, (x, y) =>
        {
            var fx = Math.Pow(Math.Clamp(1 - x / 0.92, 0, 1), 0.55);
            var fy = Math.Pow(Math.Clamp(1 - y / 0.92, 0, 1), 0.75);
            return fx * fy * (190.0 / 255);
        });
    }

    private static void Halo(DrawingContext dc, double cx = Width * 0.13,
        double cy = Height * 0.90, double rx = 330 * K, double ry = 190 * K,
        double alpha = 190.0 / 255)
    {
        Mask(dc, new Rect(0, 0, Width, Height), 64, 32, (x, y) =>
        {
            var px = x * Width;
            var py = y * Height;
            var distance = Math.Sqrt(Math.Pow((px - cx) / rx, 2) + Math.Pow((py - cy) / ry, 2));
            return Math.Pow(Math.Clamp(1 - distance, 0, 1), 1.5) * alpha;
        });
    }

    private static void Vignette(DrawingContext dc, double strength)
    {
        Mask(dc, new Rect(0, 0, Width, Height), 64, 32, (x, y) =>
        {
            var px = x * Width;
            var py = y * Height;
            var distance = Math.Sqrt(
                Math.Pow((px - Width / 2) / (Width * 0.62), 2) +
                Math.Pow((py - Height / 2) / (Height * 0.62), 2));
            return Math.Clamp((distance - 0.55) / 0.55, 0, 1) * strength;
        });
    }

    private static void BottomScrim(DrawingContext dc, double heightRatio = 0.36,
        double alpha = 205.0 / 255)
    {
        var h = Height * heightRatio;
        VerticalGradient(dc, new Rect(0, Height - h, Width, h), new C(0, 0, 0, 0),
            new C(0, 0, 0, alpha));
    }

    private static void LeftScrim(DrawingContext dc, double widthRatio, double alpha)
    {
        HorizontalGradient(dc, new Rect(0, 0, Width * widthRatio, Height),
            new C(0, 0, 0, alpha), new C(0, 0, 0, 0));
    }

    private static BitmapSource Blurred(BitmapSource image, double radius)
    {
        if (radius <= 0.01) return image;
        var width = Math.Max(32, image.PixelWidth / 4);
        var height = Math.Max(16, (int)((double)image.PixelHeight * width / image.PixelWidth));
        var scaled = new TransformedBitmap(image,
            new ScaleTransform((double)width / image.PixelWidth,
                (double)height / image.PixelHeight));
        var converted = new FormatConvertedBitmap(scaled, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);
        var pass = Math.Max(1, width / 80);
        pixels = BoxBlur(pixels, converted.PixelWidth, converted.PixelHeight, stride, pass);
        pixels = BoxBlur(pixels, converted.PixelWidth, converted.PixelHeight, stride, pass);
        var output = BitmapSource.Create(converted.PixelWidth, converted.PixelHeight,
            96, 96, PixelFormats.Bgra32, null, pixels, stride);
        output.Freeze();
        return output;
    }

    // ---------------------------------------------------------------- slice / tilt

    private static void DrawSlice(DrawingContext dc, Material material, string title)
    {
        var images = Enumerable.Range(0, 9).Select(material.Poster).ToList();
        var hue = DominantHue(images);
        VerticalGradient(dc, new Rect(0, 0, Width, Height), hue.Shade(1.06), hue.Shade(0.62));
        DrawCover(dc, Blurred(images[0], 10 * K),
            new Rect(-Width * 0.08, -Height * 0.08, Width * 1.16, Height * 1.16));
        Fill(dc, new Rect(0, 0, Width, Height), new C(hue.R, hue.G, hue.B, 0.42));
        DrawSliceWall(dc, images);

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
        var bandBrush = new LinearGradientBrush(hue.Shade(0.98).ToColor(),
            hue.Shade(0.55).ToColor(), new Point(0, 0), new Point(1, 0));
        bandBrush.Freeze();
        dc.DrawGeometry(bandBrush, null, band);

        var soft = new StreamGeometry();
        using (var ctx = soft.Open())
        {
            ctx.BeginFigure(new Point(edgeTop - Width * 0.05, 0), true, true);
            ctx.LineTo(new Point(edgeTop + Width * 0.05, 0), true, false);
            ctx.LineTo(new Point(edgeBottom + Width * 0.05, Height), true, false);
            ctx.LineTo(new Point(edgeBottom - Width * 0.05, Height), true, false);
        }
        soft.Freeze();
        var softBrush = new LinearGradientBrush(
            new C(hue.R, hue.G, hue.B, 0.92).ToColor(),
            new C(hue.R, hue.G, hue.B, 0).ToColor(),
            new Point(0, 0), new Point(1, 0));
        softBrush.Freeze();
        dc.DrawGeometry(softBrush, null, soft);

        LeftScrim(dc, 0.5, 0.36);
        VerticalGradient(dc, new Rect(0, 0, Width, Height), new C(0, 0, 0, 0),
            new C(0, 0, 0, 0.42));
        HorizontalGradient(dc, new Rect(Width * 0.18, 0, Width * 0.82, Height),
            new C(0, 0, 0, 0), new C(0, 0, 0, 0.30));
        DrawPanelTitle(dc, title);
    }

    private static void DrawSliceWall(DrawingContext dc, IReadOnlyList<BitmapSource> images)
    {
        const double tilt = -9;
        var posterHeight = Height * 0.52;
        var posterWidth = posterHeight * 2 / 3;
        var gap = posterHeight * 0.10;
        var stepX = posterWidth + gap;
        var stepY = posterHeight + gap;
        var drift = new[] { 0.18, 0.02, 0.11, -0.03, 0.09, -0.05 };
        dc.PushTransform(new RotateTransform(-tilt, Width / 2, Height / 2));
        var columns = (int)Math.Ceiling(Width * 0.92 / stepX) + 2;
        var rows = (int)Math.Ceiling(Height * 1.25 / stepY) + 2;
        var radius = posterHeight * 0.055;
        for (var column = 0; column < columns; column++)
        {
            var x = Width * 0.33 + column * stepX;
            var offset = drift[column % drift.Length] * Height;
            for (var row = 0; row < rows; row++)
            {
                var y = -Height * 0.30 + row * stepY + offset;
                var image = images[(column * 3 + row) % images.Count];
                var wobble = ((column * 5 + row * 3) % 5 - 2) * 0.9;
                var rect = new Rect(x, y, posterWidth, posterHeight);
                dc.PushTransform(new RotateTransform(-wobble,
                    rect.X + rect.Width / 2, rect.Y + rect.Height / 2));
                DrawShadow(dc, rect, 0, posterHeight * 0.035, radius * 0.9, 0.35);
                DrawCover(dc, image, rect, radius);
                var pen = new Pen(new SolidColorBrush(Color.FromArgb(46, 255, 255, 255)), 0.7);
                pen.Freeze();
                dc.DrawRoundedRectangle(null, pen, rect, radius, radius);
                dc.Pop();
            }
        }
        dc.Pop();
    }

    private static void DrawTilt(DrawingContext dc, Material material, string title,
        bool lighten)
    {
        var images = Enumerable.Range(0, 9).Select(material.Poster)
            .Select(image => lighten ? Adjusted(image, 1.12, 1.15) : image).ToList();
        Fill(dc, new Rect(0, 0, Width, Height), new C(12.0 / 255, 12.0 / 255, 16.0 / 255));
        const double tilt = -12;
        var radians = Math.Abs(tilt) * Math.PI / 180;
        var coverWidth = Width * Math.Cos(radians) + Height * Math.Sin(radians);
        var coverHeight = Width * Math.Sin(radians) + Height * Math.Cos(radians);
        var posterHeight = Height * 0.5;
        var posterWidth = posterHeight * 2 / 3;
        var gap = posterHeight * 0.09;
        var stepX = posterWidth + gap;
        var stepY = posterHeight + gap;
        var columns = (int)Math.Ceiling((coverWidth + gap) / stepX) + 1;
        var rows = (int)Math.Ceiling((coverHeight + gap) / stepY);
        var totalWidth = columns * stepX - gap;
        var totalHeight = rows * stepY - gap;
        dc.PushTransform(new RotateTransform(-tilt, Width / 2, Height / 2));
        for (var row = 0; row < rows; row++)
        {
            var shift = row % 2 == 1 ? -stepX / 2 : 0;
            for (var column = 0; column < columns; column++)
            {
                var image = images[(column + row * 3) % images.Count];
                var x = Width / 2 - totalWidth / 2 + column * stepX + shift;
                var y = Height / 2 - totalHeight / 2 + row * stepY;
                DrawCover(dc, image, new Rect(x, y, posterWidth, posterHeight), 2);
            }
        }
        dc.Pop();
        if (lighten)
        {
            TitleScrim(dc, 0.62, 0.40, 246.0 / 255);
            Halo(dc, alpha: 90.0 / 255);
            DrawTitle(dc, title, TitleLeft, TitleBottom, TitleSize, Width * 0.46);
        }
        else
        {
            Fill(dc, new Rect(0, 0, Width, Height), new C(6.0 / 255, 6.0 / 255,
                10.0 / 255, 110.0 / 255));
            LeftScrim(dc, 0.46, 122.0 / 255);
            VerticalGradient(dc, new Rect(0, 0, Width, Height), new C(0, 0, 0, 0),
                new C(0, 0, 0, 198.0 / 255));
            DrawTitle(dc, title, Width * 0.062, Height * 0.922, Height * 0.17,
                Width * 0.82);
        }
    }

    // ---------------------------------------------------------------- 02 光影长廊

    private static void DrawCinemaGallery(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 1, 5 * K, 0.04);
        BottomScrim(dc, 0.46, 160.0 / 255);
        var posterWidth = Width * 0.1456;
        var posterHeight = posterWidth * 1.5;
        var gap = 16.7 * K;
        var top = Height * 0.54;
        var total = 6 * posterWidth + 5 * gap;
        var startX = (Width - total) / 2;
        for (var index = 0; index < 6; index++)
        {
            var x = startX + index * (posterWidth + gap);
            var rect = new Rect(x, top, posterWidth, posterHeight);
            var radius = 15 * K;
            DrawShadow(dc, rect, 0, 7 * K, 10 * K, 0.5);
            DrawCover(dc, material.Poster(index), rect, radius);
        }
        DrawTopTitle(dc, title);
    }

    // ---------------------------------------------------------------- 03 锋芒

    private static void DrawDiagonalHero(DrawingContext dc, Material material, string title)
    {
        var source = material.Backdrop(0);
        var colors = VibrantColors(source);
        var background = (colors.Count > 0 ? colors[0] : new C(126.0 / 255, 80.0 / 255,
            60.0 / 255)).Shade(0.85);
        DrawCover(dc, Blurred(source, Height * 0.046), new Rect(0, 0, Width, Height));
        Fill(dc, new Rect(0, 0, Width, Height), new C(background.R, background.G,
            background.B, 0.8));

        var topX = Width * 0.55;
        var bottomX = Width * 0.40;
        var mask = new StreamGeometry();
        using (var ctx = mask.Open())
        {
            ctx.BeginFigure(new Point(topX, 0), true, true);
            ctx.LineTo(new Point(Width, 0), true, false);
            ctx.LineTo(new Point(Width, Height), true, false);
            ctx.LineTo(new Point(bottomX, Height), true, false);
        }
        mask.Freeze();
        DrawCoverPath(dc, source, new Rect(Width * 0.40, 0, Width * 0.675, Height), mask);

        var shadow = background.Shade(0.5).ToColor();
        var pen = new Pen(new SolidColorBrush(Color.FromArgb(110, shadow.R, shadow.G,
            shadow.B)), 4 * K);
        pen.Freeze();
        dc.DrawLine(pen, new Point(topX, 0), new Point(bottomX, Height));
        LeftScrim(dc, 0.34, 70.0 / 255);
        DrawPanelTitle(dc, title);
    }

    // ---------------------------------------------------------------- 04 流光叠影

    private static void DrawAuroraFan(DrawingContext dc, Material material, string title)
    {
        var source = material.Backdrop(3);
        var colors = VibrantColors(source);
        var background = (colors.Count > 0 ? colors[0] : new C(120.0 / 255, 90.0 / 255,
            70.0 / 255)).Shade(0.85);
        var cardColors = new[]
        {
            colors.Count > 1 ? colors[1] : new C(186.0 / 255, 225.0 / 255, 255.0 / 255),
            colors.Count > 2 ? colors[2] : new C(255.0 / 255, 223.0 / 255, 186.0 / 255),
        };
        DrawCover(dc, Blurred(source, Height * 0.05), new Rect(0, 0, Width, Height));
        Fill(dc, new Rect(0, 0, Width, Height), new C(background.R, background.G,
            background.B, 0.8));

        var cardSize = Height * 0.7;
        var radius = cardSize / 8;
        var square = CroppedSquare(source);
        var center = new Point(Width - Height * 0.5, Height * 0.5);
        var cards = new (BitmapSource Image, double Angle, double Dx, double Dy,
            double Blur, double Opacity, C? Tint)[]
        {
            (Blurred(square, 16 * K), 36, 7 * K, 12 * K, 9 * K, 0.4, cardColors[1]),
            (Blurred(square, 8 * K), 18, 11 * K, 16 * K, 11 * K, 0.5, cardColors[0]),
            (square, 0, 15 * K, 19 * K, 13 * K, 0.6, null),
        };
        foreach (var card in cards)
        {
            var rect = new Rect(-cardSize / 2, -cardSize / 2, cardSize, cardSize);
            dc.PushTransform(new TranslateTransform(center.X, center.Y));
            dc.PushTransform(new RotateTransform(-card.Angle));
            DrawShadow(dc, rect, card.Dx, card.Dy, card.Blur, card.Opacity);
            Clip(dc, rect, radius);
            dc.DrawImage(card.Image, CoverRect(card.Image, rect));
            if (card.Tint is { } tint)
            {
                Fill(dc, rect, new C(tint.R, tint.G, tint.B,
                    card.Tint == cardColors[0] ? 0.5 : 0.6));
            }
            dc.Pop();
            dc.Pop();
            dc.Pop();
        }
        Halo(dc);
        DrawTitle(dc, title, TitleLeft, TitleBottom, TitleSize, Width * 0.46);
    }

    // ---------------------------------------------------------------- 05 银幕裂变

    private static void DrawCinemaSlash(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 0, 2 * K, 0.58);
        const int count = 6;
        const double angle = -15;
        var spacing = 10 * K;
        var radians = angle * Math.PI / 180;
        var offset = Math.Abs(Height * Math.Tan(radians));
        var totalWidth = Width + offset;
        var sliceWidth = (totalWidth - spacing * (count - 1)) / count;
        var startX = angle < 0 ? 0 : -offset;
        var shift = Height * Math.Tan(radians);
        var safeTop = Height * 0.78;
        dc.PushClip(new RectangleGeometry(new Rect(0, 0, Width, safeTop)));
        for (var index = 0; index < count; index++)
        {
            var x1 = startX + index * (sliceWidth + spacing);
            var x2 = x1 + sliceWidth;
            var path = new StreamGeometry();
            using (var ctx = path.Open())
            {
                ctx.BeginFigure(new Point(x1, 0), true, true);
                ctx.LineTo(new Point(x2, 0), true, false);
                ctx.LineTo(new Point(x2 - shift, Height), true, false);
                ctx.LineTo(new Point(x1 - shift, Height), true, false);
            }
            path.Freeze();
            var minX = Math.Min(x1, x1 - shift);
            var maxX = Math.Max(x2, x2 - shift);
            DrawCoverPath(dc, material.Poster(index),
                new Rect(minX, 0, maxX - minX, Height), path);
            var pen = new Pen(new SolidColorBrush(Color.FromArgb(150, 255, 255, 255)),
                2 * K);
            pen.Freeze();
            dc.DrawLine(pen, new Point(x1, 0), new Point(x1 - shift, Height));
            if (index == count - 1)
                dc.DrawLine(pen, new Point(x2, 0), new Point(x2 - shift, Height));
        }
        dc.Pop();

        var band = new Rect(0, safeTop, Width, Height - safeTop);
        dc.PushClip(new RectangleGeometry(band));
        DrawCover(dc, Blurred(material.Backdrop(0), 2 * K),
            new Rect(0, 0, Width, Height));
        Fill(dc, band, new C(0, 0, 0, 0.72));
        dc.Pop();
        var hairline = new Pen(new SolidColorBrush(Color.FromArgb(40, 255, 255, 255)), 1);
        hairline.Freeze();
        dc.DrawLine(hairline, new Point(0, safeTop), new Point(Width, safeTop));

        TitleScrim(dc, 0.50, 0.22, 210.0 / 255);
        DrawTitle(dc, title, TitleLeft, TitleBottom, TitleSize, Width * 0.46);
    }

    // ---------------------------------------------------------------- 06 电影杂志

    private static void DrawEditorial(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 0, 2 * K, 0.7);
        const double split = 0.60;
        var gap = 5 * K;
        var splitX = Width * split - gap / 2;
        DrawCover(dc, material.Backdrop(1), new Rect(0, 0, splitX, Height));
        var gridX = splitX + gap;
        var gridWidth = Width - splitX - gap;
        const int columns = 2;
        const int rows = 2;
        var cellWidth = (gridWidth - gap * (columns - 1)) / columns;
        var cellHeight = (Height - gap * (rows - 1)) / rows;
        for (var index = 0; index < 4; index++)
        {
            var column = index % columns;
            var row = index / columns;
            var rect = new Rect(gridX + column * (cellWidth + gap),
                row * (cellHeight + gap), cellWidth, cellHeight);
            DrawCover(dc, material.Poster(index + 2), rect);
            var pen = new Pen(new SolidColorBrush(Color.FromArgb(46, 255, 255, 255)),
                2 * K);
            pen.Freeze();
            dc.DrawRectangle(null, pen, rect);
        }
        var hairline = new Pen(new SolidColorBrush(Color.FromArgb(40, 255, 255, 255)),
            2 * K);
        hairline.Freeze();
        dc.DrawLine(hairline, new Point(splitX, 0), new Point(splitX, Height));
        DrawDefaultTitle(dc, title);
    }

    // ---------------------------------------------------------------- 07 无限长廊

    private static void DrawInfinityWall(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 0, 4 * K, 0.55);
        const int count = 8;
        const double depth = 0.6;
        var margin = 10 * K;
        var factors = Enumerable.Range(0, count)
            .Select(index => 1 - (double)index / count * depth).ToArray();
        var unit = (Width - margin * (count + 1)) / factors.Sum();
        var x = margin;
        for (var index = 0; index < count; index++)
        {
            var factor = factors[index];
            var slotWidth = factor * unit;
            var slotHeight = Height * 0.8 * factor;
            var y = (Height - slotHeight) / 2;
            var rect = new Rect(x, y, slotWidth, slotHeight);
            var image = material.Poster(index);
            DrawCover(dc, image, rect);

            var reflection = new Rect(x, y + slotHeight + 10 * K, slotWidth, slotHeight);
            dc.PushOpacity(0.3 * factor);
            dc.PushTransform(new ScaleTransform(1, -1, 0,
                reflection.Y + reflection.Height / 2));
            DrawCover(dc, Blurred(image, 2 * K), reflection);
            dc.Pop();
            dc.Pop();

            DrawShadow(dc, rect, -8 * K, 6 * K, 14 * K, 0.55);
            DrawCover(dc, image, rect);
            var shade = (double)index / Math.Max(1, count) * 0.5;
            if (shade > 0) Fill(dc, rect, new C(0, 0, 0, shade));
            x += slotWidth + margin;
        }
        TitleScrim(dc, 0.46, 0.34, 238.0 / 255);
        DrawTitle(dc, title, TitleLeft, TitleBottom, TitleSize, Width * 0.46);
    }

    // ---------------------------------------------------------------- 08 胶片时代

    private static void DrawVintageFilm(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 2, 4 * K, 0.62);
        const int count = 5;
        var hole = Height * 0.05;
        var holeMargin = hole * 0.8;
        var stripPadding = hole + holeMargin * 2;
        var stripTop = Height * 0.19;
        var stripBottom = Height - 20 * K;
        var stripHeight = stripBottom - stripTop;
        var spacing = 10 * K;
        var frameHeight = stripHeight - stripPadding * 2;
        var frameWidth = (Width - spacing * (count + 1)) / count;

        Fill(dc, new Rect(0, stripTop, Width, stripHeight),
            new C(17.0 / 255, 17.0 / 255, 17.0 / 255));
        var holeWidth = hole * 0.7;
        var holeBrush = new SolidColorBrush(Color.FromArgb(58, 232, 232, 236));
        holeBrush.Freeze();
        var x = holeMargin;
        while (x < Width)
        {
            dc.DrawRoundedRectangle(holeBrush, null,
                new Rect(x, stripTop + holeMargin, holeWidth, hole), 3 * K, 3 * K);
            dc.DrawRoundedRectangle(holeBrush, null,
                new Rect(x, stripBottom - holeMargin - hole, holeWidth, hole),
                3 * K, 3 * K);
            x += hole * 2;
        }

        var pen = new Pen(Brushes.Black, 3 * K);
        pen.Freeze();
        for (var index = 0; index < count; index++)
        {
            var frameX = spacing + index * (frameWidth + spacing);
            var rect = new Rect(frameX, stripTop + stripPadding, frameWidth, frameHeight);
            DrawCover(dc, material.Poster(index), rect);
            dc.DrawRectangle(null, pen, rect);
        }
        DrawTopTitle(dc, title);
    }

    // ---------------------------------------------------------------- 09 镜面影院

    private static BitmapSource CropToRatio(BitmapSource image, double ratio)
    {
        var width = image.PixelWidth;
        var height = image.PixelHeight;
        int cropWidth, cropHeight;
        if ((double)width / height > ratio)
        {
            cropHeight = height;
            cropWidth = (int)(height * ratio);
        }
        else
        {
            cropWidth = width;
            cropHeight = (int)(width / ratio);
        }
        return new CroppedBitmap(image, new Int32Rect((width - cropWidth) / 2,
            (height - cropHeight) / 2, cropWidth, cropHeight));
    }

    private static void DrawMirrorCinema(DrawingContext dc, Material material, string title)
    {
        Fill(dc, new Rect(0, 0, Width, Height), new C(8.0 / 255, 8.0 / 255,
            12.0 / 255));
        const int count = 6;
        var slotTotal = Height / 2;
        var realHeight = slotTotal * 1.35;
        var reflectionHeight = slotTotal * 0.68;
        var slotWidth = Width / count;
        var targetRatio = slotWidth / realHeight;
        for (var index = 0; index < count; index++)
        {
            var cropped = CropToRatio(material.Poster(index), targetRatio);
            var x = index * slotWidth;
            var rect = new Rect(x + 0.6, 0, slotWidth - 1.2, realHeight);
            DrawCover(dc, cropped, rect);

            var reflection = new Rect(x, realHeight, slotWidth, reflectionHeight);
            dc.PushTransform(new ScaleTransform(1, -1, 0,
                reflection.Y + reflection.Height / 2));
            DrawCover(dc, Blurred(cropped, 3.5 * K), reflection);
            dc.Pop();
            VerticalGradient(dc, reflection, new C(0, 0, 0, 0.1), new C(0, 0, 0, 1));
        }
        TitleScrim(dc, alpha: 244.0 / 255);
        DrawTitle(dc, title, TitleLeft, TitleBottom, TitleSize, Width * 0.46);
    }

    // ---------------------------------------------------------------- 10 三联巨幕

    private static void DrawTripleScreen(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 0, 7 * K, 0);
        Fill(dc, new Rect(0, 0, Width, Height), new C(0, 0, 0, 0.6));
        const int count = 3;
        var margin = 40 * K;
        var bottom = Height * 0.24;
        var gap = 20 * K;
        var panelWidth = (Width - margin * 2 - gap * (count - 1)) / count;
        var panelHeight = Height - margin - bottom;
        for (var index = 0; index < count; index++)
        {
            var x = margin + index * (panelWidth + gap);
            var rect = new Rect(x, margin, panelWidth, panelHeight);
            DrawShadow(dc, rect, 0, 10 * K, 18 * K, 0.55);
            DrawCover(dc, material.Poster(index), rect);
        }
        TitleScrim(dc, 0.64, 0.26, 235.0 / 255);
        DrawTitle(dc, title, TitleLeft, TitleBottom, TitleSize, Width * 0.46);
    }

    // ---------------------------------------------------------------- 11 时光相册

    private static void DrawMemoryAlbum(DrawingContext dc, Material material, string title)
    {
        var backdrops = material.Backdrops.Count == 0 ? material.Posters : material.Backdrops;
        var backgroundIndex = 0;
        var bestLuma = -1.0;
        var start = backdrops.Count > 7 ? 6 : 0;
        var end = backdrops.Count > 7 ? Math.Min(15, backdrops.Count) : backdrops.Count;
        for (var index = start; index < end; index++)
        {
            var color = AverageColor(new[] { backdrops[index] }, 6);
            var luma = 0.299 * color.R + 0.587 * color.G + 0.114 * color.B;
            if (luma > bestLuma)
            {
                bestLuma = luma;
                backgroundIndex = index;
            }
        }
        Background(dc, material, backgroundIndex, 24 * K, 0.55);

        var posterWidth = 340 * K;
        var posterHeight = 401 * K;
        var photoHeight = posterWidth * 0.95;
        var layout = new (double Cx, double Cy, double Angle)[]
        {
            (330 * K, 230 * K, -3), (800 * K, 210 * K, 2), (1270 * K, 235 * K, -2),
            (780 * K, 560 * K, 3), (1180 * K, 555 * K, -3),
        };
        var preferences = new[] { 0, 3, 4, 5, 6 };
        for (var index = 0; index < 5; index++)
        {
            var source = material.Backdrop(preferences[index]);
            var (cx, cy, angle) = layout[index];
            var jitter = Math.Sin((index + 1) * 1.7) * 4;
            dc.PushTransform(new TranslateTransform(cx + jitter, cy));
            dc.PushTransform(new RotateTransform(-(angle + jitter)));
            var card = new Rect(-posterWidth / 2, -posterHeight / 2,
                posterWidth, posterHeight);
            DrawShadow(dc, card, 4 * K, 8 * K, 18 * K, 0.5);
            Fill(dc, card, new C(248.0 / 255, 248.0 / 255, 248.0 / 255));
            var photo = new Rect(card.X + posterWidth * 0.06,
                card.Y + posterWidth * 0.06, posterWidth * 0.88, photoHeight);
            DrawCover(dc, source, photo);
            var pen = new Pen(new SolidColorBrush(Color.FromArgb(28, 0, 0, 0)), 1);
            pen.Freeze();
            dc.DrawRectangle(null, pen, photo);
            var tapeWidth = posterWidth * 0.34;
            var tapeHeight = posterWidth * 0.06;
            Fill(dc, new Rect(-tapeWidth / 2, card.Y - tapeHeight * 0.25,
                tapeWidth, tapeHeight), new C(1, 250.0 / 255, 220.0 / 255, 0.43));
            dc.Pop();
            dc.Pop();
        }
        DrawDefaultTitle(dc, title);
    }

    // ---------------------------------------------------------------- 12 漫画分镜

    private sealed class SeededRandom
    {
        private int _state;
        public SeededRandom(int seed) => _state = seed * 1234;
        public double Next()
        {
            _state = (_state * 9301 + 49297) % 233280;
            return (double)_state / 233280;
        }
    }

    private static void DrawComicPanels(DrawingContext dc, Material material, string title)
    {
        Fill(dc, new Rect(0, 0, Width, Height), new C(1, 1, 1));
        if (material.Backdrops.Count > 0)
        {
            dc.PushOpacity(0.2);
            DrawCover(dc, material.Backdrops[0], new Rect(0, 0, Width, Height));
            dc.Pop();
        }
        var images = material.Backdrops.Count > 1
            ? material.Backdrops.Skip(1).ToList()
            : material.Posters.ToList();
        var count = Math.Min(5, images.Count);
        if (count == 0) return;
        var margin = 20 * K;
        var gutter = 8 * K;
        var border = 3 * K;
        var random = new SeededRandom(7);

        var rows = new List<int>();
        var used = 0;
        while (used < count)
        {
            var remaining = count - used;
            var columns = 1 + (int)(random.Next() * 3);
            columns = Math.Min(columns, remaining);
            if (remaining - columns == 1 && columns < 3) columns++;
            else if (remaining - columns == 1) columns--;
            rows.Add(Math.Max(1, columns));
            used += columns;
        }

        var availableHeight = Height - margin * 2 - (rows.Count - 1) * gutter;
        var rowHeight = availableHeight / rows.Count;
        var index = 0;
        var y = margin;
        foreach (var columns in rows)
        {
            var availableWidth = Width - margin * 2 - (columns - 1) * gutter;
            var ratios = Enumerable.Range(0, columns)
                .Select(_ => 1 + random.Next() * 0.5).ToArray();
            var total = ratios.Sum();
            var x = margin;
            for (var column = 0; column < columns; column++)
            {
                var cellWidth = ratios[column] / total * availableWidth;
                if (index >= count) break;
                var rect = new Rect(x, y, cellWidth, rowHeight);
                DrawCover(dc, images[index], rect);
                var pen = new Pen(Brushes.Black, border);
                pen.Freeze();
                dc.DrawRectangle(null, pen, rect);
                index++;
                x += cellWidth + gutter;
            }
            y += rowHeight + gutter;
        }
        DrawDefaultTitle(dc, title);
    }

    // ---------------------------------------------------------------- 13 典藏书架

    private static void DrawCollectorStack(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 1, 24 * K, 0.58);
        var heroWidth = 420 * K;
        var heroHeight = 600 * K;
        var backWidth = 400 * K;
        var backHeight = 572 * K;
        var center = new Point(Width * 0.55, Height * 0.5);
        var offsets = new (double Dx, double Dy, double Angle)[]
        {
            (-78 * K, -40 * K, -7), (68 * K, -32 * K, 6), (-62 * K, 46 * K, 4),
            (66 * K, 50 * K, -5), (0, 70 * K, 2),
        };
        Mask(dc, new Rect(0, 0, Width, Height), 64, 32, (x, y) =>
        {
            var px = x * Width;
            var py = y * Height;
            var distance = Math.Sqrt(Math.Pow((px - center.X) / (620 * K), 2) +
                Math.Pow((py - center.Y) / (460 * K), 2));
            return Math.Pow(Math.Clamp(1 - distance, 0, 1), 2) * (64.0 / 255);
        });

        var backIndices = new[] { 2, 4, 5, 6, 7 };
        for (var index = 0; index < 5; index++)
        {
            var (dx, dy, angle) = offsets[index];
            DrawStackCard(dc, material.Poster(backIndices[index]), backWidth, backHeight,
                new Point(center.X + dx, center.Y + dy), angle, 18 * K, 10 * K);
        }
        DrawStackCard(dc, material.Poster(3), heroWidth, heroHeight, center, 0, 22 * K, 14 * K);
        DrawDefaultTitle(dc, title);
    }

    private static void DrawStackCard(DrawingContext dc, BitmapSource source,
        double cardWidth, double cardHeight, Point center, double angle,
        double shadowBlur, double shadowOffset)
    {
        var padding = 4 * K;
        var rect = new Rect(-cardWidth / 2, -cardHeight / 2, cardWidth, cardHeight);
        dc.PushTransform(new TranslateTransform(center.X, center.Y));
        dc.PushTransform(new RotateTransform(-angle));
        DrawShadow(dc, rect, 6 * K, shadowOffset, shadowBlur, 0.55);
        Fill(dc, rect, new C(246.0 / 255, 246.0 / 255, 246.0 / 255));
        var photo = new Rect(rect.X + padding, rect.Y + padding,
            rect.Width - padding * 2, rect.Height - padding * 2);
        DrawCover(dc, source, photo);
        var pen = new Pen(new SolidColorBrush(Color.FromArgb(36, 0, 0, 0)), 1);
        pen.Freeze();
        dc.DrawRectangle(null, pen, photo);
        dc.Pop();
        dc.Pop();
    }

    // ---------------------------------------------------------------- 14 蜂巢万象

    private static Geometry HexPath(double cx, double cy, double radius)
    {
        var path = new StreamGeometry();
        using (var ctx = path.Open())
        {
            for (var index = 0; index < 6; index++)
            {
                var angle = (30 + 60 * index) * Math.PI / 180;
                var point = new Point(cx + radius * Math.Cos(angle),
                    cy + radius * Math.Sin(angle));
                if (index == 0) ctx.BeginFigure(point, true, true);
                else ctx.LineTo(point, true, false);
            }
        }
        path.Freeze();
        return path;
    }

    private static void DrawHexaMosaic(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 2, 6 * K, 0.68);
        const int count = 21;
        var gap = 5 * K;
        const int columns = 7;
        const int rows = 3;
        var radius = Math.Min(Width * 0.94 / (columns * Math.Sqrt(3)),
            Height * 0.75 / (2 + 1.5 * (rows - 1)));
        var hexWidth = Math.Sqrt(3) * radius;
        var hexHeight = radius * 2;
        var totalHeight = radius * 2 + (rows - 1) * 1.5 * radius;
        var top = (Height - totalHeight) / 2 - 56 * K;
        for (var row = 0; row < rows; row++)
        {
            var offset = row % 2 * hexWidth / 2;
            var centers = Enumerable.Range(0, columns)
                .Select(column => column * hexWidth + offset).ToArray();
            var left = centers.Min() - hexWidth / 2;
            var right = centers.Max() + hexWidth / 2;
            var shift = (Width - (right - left)) / 2 - left;
            var cy = top + radius + row * 1.5 * radius;
            for (var column = 0; column < columns; column++)
            {
                var index = (row * columns + column) % count;
                var cx = shift + centers[column];
                var path = HexPath(cx, cy, radius - gap / 2);
                DrawCoverPath(dc, material.Poster(index),
                    new Rect(cx - hexWidth / 2, cy - hexHeight / 2, hexWidth, hexHeight),
                    path);
                var pen = new Pen(new SolidColorBrush(Color.FromArgb(70, 0, 0, 0)),
                    2 * K);
                pen.Freeze();
                dc.DrawGeometry(null, pen, path);
            }
        }
        DrawDefaultTitle(dc, title);
    }

    // ---------------------------------------------------------------- 15 星环影院

    private static void DrawOrbitCinema(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 5, 24 * K, 0.84);
        var heroSource = material.Poster(0);
        var sides = new (double Angle, BitmapSource Image)[]
        {
            (-72, material.Poster(1)), (-45, material.Poster(2)),
            (-22, material.Poster(3)), (22, material.Poster(4)),
            (45, material.Poster(5)), (72, material.Poster(6)),
        };
        var cx = Width / 2;
        var cy = Height * 0.35;
        var rx = Width * 0.39;
        var ry = Height * 0.225;
        var heroWidth = Width * 0.2625;
        var heroHeight = Height * 0.75;

        Mask(dc, new Rect(0, 0, Width, Height), 64, 32, (x, y) =>
        {
            var px = x * Width;
            var py = y * Height;
            var distance = Math.Sqrt(Math.Pow((px - cx) / (560 * K), 2) +
                Math.Pow((py - (cy + 325 * K)) / (75 * K), 2));
            return Math.Pow(Math.Clamp(1 - distance, 0, 1), 1.5) * (120.0 / 255);
        });

        foreach (var (angle, source) in sides.OrderByDescending(item => Math.Abs(item.Angle)))
        {
            var radians = angle * Math.PI / 180;
            var factor = 0.35 + 0.55 * Math.Cos(radians);
            var itemWidth = heroWidth * factor;
            var itemHeight = heroHeight * factor;
            var x = cx + Math.Sin(radians) * rx;
            var y = cy + Math.Cos(radians) * ry;
            var opacity = 0.55 + 0.45 * Math.Cos(radians);
            var border = Math.Max(2 * K, itemWidth * 0.008);
            DrawOrbitCard(dc, source, new Point(x, y), itemWidth, itemHeight,
                angle * 0.14, border, opacity);
        }
        DrawOrbitCard(dc, heroSource, new Point(cx, cy + ry), heroWidth, heroHeight,
            0, 3 * K, 1);
        Vignette(dc, 0.26);
        DrawDefaultTitle(dc, title);
    }

    private static void DrawOrbitCard(DrawingContext dc, BitmapSource source, Point center,
        double cardWidth, double cardHeight, double angle, double border, double opacity)
    {
        var rect = new Rect(-cardWidth / 2, -cardHeight / 2, cardWidth, cardHeight);
        dc.PushTransform(new TranslateTransform(center.X, center.Y));
        dc.PushTransform(new RotateTransform(-angle));
        dc.PushOpacity(opacity);
        var outer = new Rect(rect.X - border, rect.Y - border,
            rect.Width + border * 2, rect.Height + border * 2);
        DrawShadow(dc, outer, 0, 7 * K, 16 * K, 0.5);
        Fill(dc, outer, new C(1, 1, 1));
        DrawCover(dc, source, rect);
        var pen = new Pen(new SolidColorBrush(Color.FromArgb(46, 0, 0, 0)), 1);
        pen.Freeze();
        dc.DrawRectangle(null, pen, rect);
        dc.Pop();
        dc.Pop();
        dc.Pop();
    }

    // ---------------------------------------------------------------- 16 等距画廊

    private static Geometry DiamondPath(double cx, double cy, double width, double height)
    {
        var path = new StreamGeometry();
        using (var ctx = path.Open())
        {
            ctx.BeginFigure(new Point(cx, cy - height / 2), true, true);
            ctx.LineTo(new Point(cx + width / 2, cy), true, false);
            ctx.LineTo(new Point(cx, cy + height / 2), true, false);
            ctx.LineTo(new Point(cx - width / 2, cy), true, false);
        }
        path.Freeze();
        return path;
    }

    private static void DrawIsometricGrid(DrawingContext dc, Material material, string title)
    {
        Background(dc, material, 1, 24 * K, 0.48);
        var images = Enumerable.Range(0, 20).Select(material.Backdrop).ToList();
        var count = images.Count;
        var tile = Height * 0.18;
        var gap = 5 * K;
        var isoWidth = tile * Math.Sqrt(3);
        var isoHeight = tile;
        const int columns = 4;
        var rows = (int)Math.Ceiling((double)count / columns);
        var gridCenterX = (columns - 1) / 2.0;
        var gridCenterY = (rows - 1) / 2.0;
        var originX = Width / 2 + 100 * K;
        var originY = Height * 0.5;
        var positions = new List<(double X, double Y, BitmapSource Image)>();
        for (var row = 0; row < rows; row++)
        {
            for (var column = 0; column < columns; column++)
            {
                var index = row * columns + column;
                if (index >= count) break;
                var ii = column - gridCenterX;
                var jj = row - gridCenterY;
                var x = originX + (ii - jj) * (isoWidth + gap) / 2;
                var y = originY + (ii + jj) * (isoHeight + gap) / 2;
                positions.Add((x, y, images[index]));
            }
        }

        var shadowBrush = new SolidColorBrush(Color.FromArgb(95, 0, 0, 0));
        shadowBrush.Freeze();
        foreach (var (x, y, _) in positions)
        {
            dc.DrawGeometry(shadowBrush, null,
                DiamondPath(x, y + 9 * K, isoWidth, isoHeight));
        }
        var hairline = new Pen(new SolidColorBrush(Color.FromArgb(34, 255, 255, 255)),
            2 * K);
        hairline.Freeze();
        foreach (var (x, y, image) in positions)
        {
            var path = DiamondPath(x, y, isoWidth, isoHeight);
            DrawCoverPath(dc, Adjusted(image, 1.06, 1.04),
                new Rect(x - isoWidth / 2, y - isoHeight / 2, isoWidth, isoHeight), path);
            dc.DrawGeometry(null, hairline, path);
        }
        DrawDefaultTitle(dc, title);
    }

    // ---------------------------------------------------------------- 字体

    private static FontFamily LoadCoverFont()
    {
        try
        {
            var path = Path.Combine(AppContext.BaseDirectory,
                "Assets", "Fonts", "SmileySans-Oblique.otf");
            if (File.Exists(path))
            {
                var glyph = new GlyphTypeface(new Uri(path));
                var name = glyph.FamilyNames.Values.FirstOrDefault() ?? "Smiley Sans";
                return new FontFamily(new Uri(Path.GetDirectoryName(path)! +
                    Path.DirectorySeparatorChar), "./#" + name);
            }
        }
        catch (Exception)
        {
            // 落回系统字体。
        }
        return new FontFamily("Microsoft YaHei UI, Segoe UI");
    }
}
