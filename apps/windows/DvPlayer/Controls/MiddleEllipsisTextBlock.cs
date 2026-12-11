using System;
using System.Globalization;
using System.Windows;
using System.Windows.Media;

namespace DvPlayer.Controls;

/// <summary>
/// 中间省略的文本：主机名保留首尾、用省略号连接，端口作为固定后缀始终可见。
///
/// WPF 的 <see cref="System.Windows.Controls.TextBlock"/> 只有尾部省略，长
/// plex.direct 域名会把端口一起截掉；这里按可用宽度做中间省略，和 mac /
/// Android 的线路列表一致。
/// </summary>
public sealed class MiddleEllipsisTextBlock : FrameworkElement
{
    public static readonly DependencyProperty TextProperty = DependencyProperty.Register(
        nameof(Text), typeof(string), typeof(MiddleEllipsisTextBlock),
        new FrameworkPropertyMetadata(string.Empty, OnContentChanged));

    /// <summary>固定后缀（通常是 `:32400`），不参与省略。</summary>
    public static readonly DependencyProperty SuffixProperty = DependencyProperty.Register(
        nameof(Suffix), typeof(string), typeof(MiddleEllipsisTextBlock),
        new FrameworkPropertyMetadata(string.Empty, OnContentChanged));

    public static readonly DependencyProperty FontFamilyProperty =
        System.Windows.Controls.TextBlock.FontFamilyProperty.AddOwner(
            typeof(MiddleEllipsisTextBlock),
            new FrameworkPropertyMetadata(
                new FontFamily("Segoe UI Variable Text, Segoe UI"),
                FrameworkPropertyMetadataOptions.AffectsMeasure));

    public static readonly DependencyProperty FontSizeProperty =
        System.Windows.Controls.TextBlock.FontSizeProperty.AddOwner(
            typeof(MiddleEllipsisTextBlock),
            new FrameworkPropertyMetadata(14d, FrameworkPropertyMetadataOptions.AffectsMeasure));

    public static readonly DependencyProperty FontWeightProperty =
        System.Windows.Controls.TextBlock.FontWeightProperty.AddOwner(
            typeof(MiddleEllipsisTextBlock),
            new FrameworkPropertyMetadata(FontWeights.Normal, FrameworkPropertyMetadataOptions.AffectsMeasure));

    public static readonly DependencyProperty ForegroundProperty =
        System.Windows.Controls.TextBlock.ForegroundProperty.AddOwner(
            typeof(MiddleEllipsisTextBlock),
            new FrameworkPropertyMetadata(Brushes.Black, FrameworkPropertyMetadataOptions.AffectsRender));

    private string _display = string.Empty;
    private FormattedText? _displayText;
    private FormattedText? _suffixText;

    public string Text
    {
        get => (string)GetValue(TextProperty);
        set => SetValue(TextProperty, value);
    }

    public string Suffix
    {
        get => (string)GetValue(SuffixProperty);
        set => SetValue(SuffixProperty, value);
    }

    public FontFamily FontFamily
    {
        get => (FontFamily)GetValue(FontFamilyProperty);
        set => SetValue(FontFamilyProperty, value);
    }

    public double FontSize
    {
        get => (double)GetValue(FontSizeProperty);
        set => SetValue(FontSizeProperty, value);
    }

    public FontWeight FontWeight
    {
        get => (FontWeight)GetValue(FontWeightProperty);
        set => SetValue(FontWeightProperty, value);
    }

    public Brush Foreground
    {
        get => (Brush)GetValue(ForegroundProperty);
        set => SetValue(ForegroundProperty, value);
    }

    protected override Size MeasureOverride(Size availableSize)
    {
        _suffixText = Format(Suffix ?? string.Empty);
        var full = Format(Text ?? string.Empty);

        var width = double.IsInfinity(availableSize.Width)
            ? full.Width + _suffixText.Width
            : Math.Max(0, availableSize.Width);
        var budget = Math.Max(0, width - _suffixText.Width);
        _display = Ellipsize(Text ?? string.Empty, budget);
        _displayText = Format(_display);

        var height = Math.Max(_displayText.Height, _suffixText.Height);
        return new Size(width, height);
    }

    protected override void OnRender(DrawingContext dc)
    {
        if (_suffixText is null)
        {
            return;
        }

        _displayText ??= Format(_display);
        var y = Math.Max(0, (ActualHeight - _displayText.Height) / 2);
        dc.DrawText(_displayText, new Point(0, y));
        var suffixY = Math.Max(0, (ActualHeight - _suffixText.Height) / 2);
        // 端口紧贴主机名实际结束位置；只有主机名被省略到右边界时才贴右。
        var suffixX = Math.Min(Math.Max(0, ActualWidth - _suffixText.Width), _displayText.Width);
        dc.DrawText(_suffixText, new Point(suffixX, suffixY));
    }

    protected override void OnDpiChanged(DpiScale oldDpi, DpiScale newDpi) => InvalidateMeasure();

    private FormattedText Format(string text) => new(
        text,
        CultureInfo.CurrentUICulture,
        FlowDirection.LeftToRight,
        new Typeface(FontFamily, FontStyles.Normal, FontWeight, FontStretches.Normal),
        FontSize,
        Foreground,
        VisualTreeHelper.GetDpi(this).PixelsPerDip);

    private string Ellipsize(string text, double budget)
    {
        if (budget <= 0)
        {
            return string.Empty;
        }

        if (Format(text).Width <= budget)
        {
            return text;
        }

        const string ellipsis = "…";
        var low = 0;
        var high = text.Length;
        var best = ellipsis;
        while (low <= high)
        {
            var keep = (low + high) / 2;
            var head = keep / 2;
            var tail = keep - head;
            var candidate = text[..head] + ellipsis + (tail > 0 ? text[^tail..] : string.Empty);
            if (Format(candidate).Width <= budget)
            {
                best = candidate;
                low = keep + 1;
            }
            else
            {
                high = keep - 1;
            }
        }

        return best;
    }

    private static void OnContentChanged(DependencyObject d, DependencyPropertyChangedEventArgs e) =>
        ((MiddleEllipsisTextBlock)d).InvalidateMeasure();
}
