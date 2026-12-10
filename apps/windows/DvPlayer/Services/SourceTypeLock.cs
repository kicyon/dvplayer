namespace DvPlayer.Services;

/// <summary>
/// 编辑已有媒体源时类型锁定：保存沿用原类型，只有新增才采用界面选择的类型。
/// 表单在编辑态把类型显示成只读；这里再兜一层，界面状态被绕过也不会改掉已有源的类型。
/// </summary>
internal static class SourceTypeLock
{
    public static string EffectiveKind(string? originalKind, string selected) =>
        string.IsNullOrEmpty(originalKind) ? selected : originalKind;
}
