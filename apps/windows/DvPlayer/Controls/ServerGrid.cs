using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace DvPlayer.Controls;

/// <summary>
/// 服务器卡片网格：列数按可用宽度算，列宽均分，行高取这一行最高的卡片。
///
/// 和 macOS 的 `SourcesPage` 一致（`GridItem(.adaptive(minimum: 300))`）：
/// 窗口越宽列越多，卡片跟着变宽，不再固定 320。卡片模板不要再写宽度和间距，
/// 由这里统一给（<see cref="Gap"/>）。
/// </summary>
public class ServerGrid : Panel
{
    /// <summary>卡片最小宽度：放不下就减一列。</summary>
    public static readonly DependencyProperty MinCardWidthProperty = DependencyProperty.Register(
        nameof(MinCardWidth), typeof(double), typeof(ServerGrid),
        new PropertyMetadata(300d, OnLayoutChanged));

    /// <summary>卡片之间的横向 / 纵向间距。</summary>
    public static readonly DependencyProperty GapProperty = DependencyProperty.Register(
        nameof(Gap), typeof(double), typeof(ServerGrid),
        new PropertyMetadata(16d, OnLayoutChanged));

    public double MinCardWidth
    {
        get => (double)GetValue(MinCardWidthProperty);
        set => SetValue(MinCardWidthProperty, value);
    }

    public double Gap
    {
        get => (double)GetValue(GapProperty);
        set => SetValue(GapProperty, value);
    }

    /// <summary>整行通栏（分组标题用）：独占一行，不参与列数计算。</summary>
    public static readonly DependencyProperty FullWidthProperty = DependencyProperty.RegisterAttached(
        "FullWidth", typeof(bool), typeof(ServerGrid),
        new PropertyMetadata(false, OnChildLayoutChanged));

    public static bool GetFullWidth(UIElement element) => (bool)element.GetValue(FullWidthProperty);
    public static void SetFullWidth(UIElement element, bool value) => element.SetValue(FullWidthProperty, value);

    private static void OnChildLayoutChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is UIElement child && VisualTreeHelper.GetParent(child) is ServerGrid grid)
        {
            grid.InvalidateMeasure();
        }
    }

    private static void OnLayoutChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((ServerGrid)d).InvalidateMeasure();

    protected override Size MeasureOverride(Size availableSize)
    {
        var (columns, cardWidth) = Metrics(availableSize.Width);
        double total = 0;
        double rowHeight = 0;
        var inRow = 0;

        void FlushRow()
        {
            if (inRow == 0)
            {
                return;
            }
            total += rowHeight + Gap;
            rowHeight = 0;
            inRow = 0;
        }

        foreach (UIElement child in InternalChildren)
        {
            if (GetFullWidth(child))
            {
                FlushRow();
                child.Measure(new Size(availableSize.Width, double.PositiveInfinity));
                total += child.DesiredSize.Height + Gap;
                continue;
            }

            child.Measure(new Size(cardWidth, double.PositiveInfinity));
            rowHeight = Math.Max(rowHeight, child.DesiredSize.Height);

            if (++inRow == columns)
            {
                FlushRow();
            }
        }

        FlushRow();
        var width = double.IsInfinity(availableSize.Width) ? cardWidth : availableSize.Width;
        return new Size(width, total > 0 ? Math.Max(0, total - Gap) : 0);
    }

    protected override Size ArrangeOverride(Size finalSize)
    {
        var (columns, cardWidth) = Metrics(finalSize.Width);
        double y = 0;
        var row = new List<UIElement>();
        var inRow = 0;

        void FlushRow()
        {
            if (row.Count == 0)
            {
                return;
            }
            double rowHeight = 0;
            foreach (var child in row)
            {
                rowHeight = Math.Max(rowHeight, child.DesiredSize.Height);
            }
            for (var i = 0; i < row.Count; i++)
            {
                var x = i * (cardWidth + Gap);
                row[i].Arrange(new Rect(x, y, cardWidth, rowHeight));
            }
            y += rowHeight + Gap;
            row.Clear();
            inRow = 0;
        }

        foreach (UIElement child in InternalChildren)
        {
            if (GetFullWidth(child))
            {
                FlushRow();
                child.Arrange(new Rect(0, y, finalSize.Width, child.DesiredSize.Height));
                y += child.DesiredSize.Height + Gap;
                continue;
            }

            row.Add(child);
            if (++inRow == columns)
            {
                FlushRow();
            }
        }

        FlushRow();
        var height = y > 0 ? Math.Max(0, y - Gap) : 0;
        return new Size(finalSize.Width, height);
    }

    /// <summary>列数与每列宽度：`floor((宽 + 间距) / (最小宽 + 间距))`。</summary>
    private (int Columns, double Width) Metrics(double available)
    {
        var min = Math.Max(120, MinCardWidth);
        var gap = Math.Max(0, Gap);
        if (double.IsInfinity(available) || available <= 0)
        {
            return (1, min);
        }

        var columns = Math.Max(1, (int)Math.Floor((available + gap) / (min + gap)));
        var width = (available - gap * (columns - 1)) / columns;
        return (columns, Math.Max(0, width));
    }
}
