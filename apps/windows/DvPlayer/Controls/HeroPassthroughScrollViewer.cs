using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace DvPlayer.Controls;

/// <summary>
/// 能让 Hero 透过的 ScrollViewer。
///
/// ScrollViewer 的 HitTestCore 按 WPF 设计在边界内即使背景全空也永远命中自己
/// （dotnet/wpf 源码注释：「always wants to be hit even when transparent」，为的是
/// 接滚轮/拖动）。首页这种 ScrollViewer 叠在 Hero 上的布局里，Hero 露出区域的
/// MouseEnter / 点击全被它截走：悬停箭头不淡入、点本体不进详情
/// （2026-12-11 真机实测：Hero 中心最上层命中 visual 就是 OverviewRoot 本身）。
///
/// 页面给 <see cref="ShouldPassThrough"/> 赋值，「Hero 还露着」的区域里的点返回
/// null 让命中落到下层 Hero；其余区域保持基类自命中，滚轮 / 拖动 / 内容点击不受影响。
/// </summary>
public class HeroPassthroughScrollViewer : ScrollViewer
{
    /// <summary>本 ScrollViewer 坐标里的点是否该把命中让给 Hero。</summary>
    public Func<Point, bool>? ShouldPassThrough { get; set; }

    /// <summary>
    /// 把 Hero 收到的滚轮转给本 ScrollViewer 滚动。
    ///
    /// MouseWheelEventArgs 的公开构造链（MouseEventArgs -> InputEventArgs ->
    /// RoutedEventArgs()）不会填 RoutedEvent（WPF 只在内部输入管线里补），而
    /// RoutedEvent 为 null 的 args 一碰就炸：RaiseEvent 它崩在 set_Source，
    /// 直接喂 ScrollViewer.OnMouseWheel 崩在它末尾的 e.Handled = true（set_Handled）
    /// ——2026-12-11 真机两种转发都实测崩过进程。所以这里手动补上
    /// RoutedEvent，再直接调受保护的 OnMouseWheel 走 ScrollViewer 自己的滚动
    /// 算法（ScrollInfo.MouseWheelDown/Up），步长与内容区真实滚轮完全一致。
    /// </summary>
    internal void ForwardWheel(MouseDevice device, int delta)
    {
        var args = new MouseWheelEventArgs(device, Environment.TickCount, delta);
        args.RoutedEvent = Mouse.MouseWheelEvent;
        OnMouseWheel(args);
    }

    protected override HitTestResult? HitTestCore(PointHitTestParameters hitTestParameters)
    {
        if (ShouldPassThrough?.Invoke(hitTestParameters.HitPoint) == true)
        {
            return null;
        }

        return base.HitTestCore(hitTestParameters);
    }
}