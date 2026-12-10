namespace DvPlayer.Services;

/// <summary>测试程序不加载播放链路：只留一个不落盘的日志空实现给 Danmaku.cs 编译。</summary>
internal static class Trace
{
    public static void Write(string line)
    {
    }
}
